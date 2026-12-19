//! TLS for AirDrop: encryption only, no peer authentication (§6.1).
//!
//! Both sides offer TLS 1.2 and 1.3 and nothing older (TLS-1). The receiver
//! presents a self-signed certificate made once per install, and does not ask
//! clients for a certificate (older iPhones reject the request). The sender
//! checks no hostname or chain and presents no certificate (TLS-2, TLS-3).
//! Handshake signatures are still verified, so a peer has to hold the key for
//! the certificate it shows.
//!
//! The crypto is rustls's process-wide default provider, which the
//! application installs, for example with
//! `rustls::crypto::ring::default_provider().install_default()`. That keeps
//! this crate free of C code, so it builds for any target.

use std::io;
use std::path::Path;
use std::sync::Arc;

use p256::ecdsa::signature::Signer;
use p256::pkcs8::EncodePrivateKey;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{
    CryptoProvider, WebPkiSupportedAlgorithms, verify_tls12_signature, verify_tls13_signature,
};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, ServerConfig, SignatureScheme};

pub use rustls;

/// A certificate and its key.
#[derive(Debug)]
pub struct Identity {
    pub cert: CertificateDer<'static>,
    key: PrivatePkcs8KeyDer<'static>,
    chain: Vec<CertificateDer<'static>>,
}

impl Clone for Identity {
    fn clone(&self) -> Self {
        Identity {
            cert: self.cert.clone(),
            key: self.key.clone_key(),
            chain: self.chain.clone(),
        }
    }
}

const CERT_FILE: &str = "tls-cert.der";
const KEY_FILE: &str = "tls-key.der";

impl Identity {
    /// A fresh self-signed certificate on a P-256 key (TLS-2).
    pub fn generate() -> io::Result<Self> {
        let key = loop {
            let mut bytes = [0u8; 32];
            getrandom::fill(&mut bytes).map_err(|e| io::Error::other(e.to_string()))?;
            // Fails only for the rare value outside the curve's order.
            if let Ok(key) = p256::ecdsa::SigningKey::from_bytes(&bytes.into()) {
                break EcKey::new(key);
            }
        };
        let mut params = rcgen::CertificateParams::new(Vec::new()).map_err(io::Error::other)?;
        let mut serial = [0u8; 16];
        getrandom::fill(&mut serial).map_err(|e| io::Error::other(e.to_string()))?;
        // Positive, as DER integers for serial numbers must be.
        serial[0] &= 0x7f;
        params.serial_number = Some(rcgen::SerialNumber::from_slice(&serial));
        params.distinguished_name = rcgen::DistinguishedName::new();
        params
            .distinguished_name
            .push(rcgen::DnType::CommonName, "Owly");
        let cert = params.self_signed(&key).map_err(io::Error::other)?;
        let pkcs8 = key.key.to_pkcs8_der().map_err(io::Error::other)?;
        Ok(Identity {
            cert: cert.der().clone(),
            key: PrivatePkcs8KeyDer::from(pkcs8.as_bytes().to_vec()),
            chain: Vec::new(),
        })
    }

    /// The identity stored in `dir`, made on first use. The key file is
    /// readable by its owner only.
    pub fn load_or_generate(dir: &Path) -> io::Result<Self> {
        let (cert_path, key_path) = (dir.join(CERT_FILE), dir.join(KEY_FILE));
        match (std::fs::read(&cert_path), std::fs::read(&key_path)) {
            (Ok(cert), Ok(key)) => Ok(Identity {
                cert: CertificateDer::from(cert),
                key: PrivatePkcs8KeyDer::from(key),
                chain: Vec::new(),
            }),
            _ => {
                let identity = Self::generate()?;
                std::fs::create_dir_all(dir)?;
                write_private(&key_path, identity.key.secret_pkcs8_der())?;
                std::fs::write(&cert_path, identity.cert.as_ref())?;
                Ok(identity)
            }
        }
    }

    /// An identity from DER bytes: the leaf, its intermediates, and the
    /// PKCS#8 private key.
    pub fn from_der(cert: Vec<u8>, chain: Vec<Vec<u8>>, key: Vec<u8>) -> Self {
        Identity {
            cert: CertificateDer::from(cert),
            key: PrivatePkcs8KeyDer::from(key),
            chain: chain.into_iter().map(CertificateDer::from).collect(),
        }
    }

    fn certificates(&self) -> Vec<CertificateDer<'static>> {
        let mut all = vec![self.cert.clone()];
        all.extend(self.chain.iter().cloned());
        all
    }

    fn key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(self.key.clone_key())
    }
}

fn write_private(path: &Path, data: &[u8]) -> io::Result<()> {
    use std::io::Write;
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    options.open(path)?.write_all(data)
}

/// A P-256 key that signs for rcgen without rcgen's own crypto backend.
struct EcKey {
    key: p256::ecdsa::SigningKey,
    public: Vec<u8>,
}

impl EcKey {
    fn new(key: p256::ecdsa::SigningKey) -> Self {
        let public = key
            .verifying_key()
            .to_encoded_point(false)
            .as_bytes()
            .to_vec();
        EcKey { key, public }
    }
}

impl rcgen::PublicKeyData for EcKey {
    /// The uncompressed point, as SubjectPublicKeyInfo carries it.
    fn der_bytes(&self) -> &[u8] {
        &self.public
    }

    fn algorithm(&self) -> &'static rcgen::SignatureAlgorithm {
        &rcgen::PKCS_ECDSA_P256_SHA256
    }
}

impl rcgen::SigningKey for EcKey {
    /// ECDSA over SHA-256, DER-encoded.
    fn sign(&self, msg: &[u8]) -> Result<Vec<u8>, rcgen::Error> {
        let signature: p256::ecdsa::Signature = self.key.sign(msg);
        Ok(signature.to_der().as_bytes().to_vec())
    }
}

fn provider() -> io::Result<Arc<CryptoProvider>> {
    CryptoProvider::get_default().cloned().ok_or_else(|| {
        io::Error::other("no rustls crypto provider installed; the application has to install one")
    })
}

/// TLS-1: 1.2 and 1.3 only. rustls has nothing older.
pub const VERSIONS: &[&rustls::SupportedProtocolVersion] =
    &[&rustls::version::TLS13, &rustls::version::TLS12];

/// The receiver's configuration. Clients are not asked for a certificate at
/// all: an older iPhone presenting its own certificate when challenged fails
/// the handshake ("bad certificate"), and AirDrop authentication rides on the
/// validation record in `/Discover`, not on TLS client auth.
pub fn server_config(identity: &Identity) -> io::Result<Arc<ServerConfig>> {
    let provider = provider()?;
    let mut config = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(VERSIONS)
        .map_err(io::Error::other)?
        .with_no_client_auth()
        .with_single_cert(identity.certificates(), identity.key())
        .map_err(io::Error::other)?;
    config.max_fragment_size = None;
    config.send_tls13_tickets = 0;
    Ok(Arc::new(config))
}

/// The sender's configuration. `identity` is a client certificate to
/// present; senders don't need one (TLS-3), it's there for tests.
pub fn client_config(identity: Option<&Identity>) -> io::Result<Arc<ClientConfig>> {
    client_config_with_versions(identity, VERSIONS)
}

/// A sender configuration offering only some of [`VERSIONS`], for tests.
#[doc(hidden)]
pub fn client_config_with_versions(
    identity: Option<&Identity>,
    versions: &[&'static rustls::SupportedProtocolVersion],
) -> io::Result<Arc<ClientConfig>> {
    let provider = provider()?;
    let verifier = Arc::new(AnyServer(provider.signature_verification_algorithms));
    let builder = ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(versions)
        .map_err(io::Error::other)?
        .dangerous()
        .with_custom_certificate_verifier(verifier);
    let config = match identity {
        Some(identity) => builder
            .with_client_auth_cert(identity.certificates(), identity.key())
            .map_err(io::Error::other)?,
        None => builder.with_no_client_auth(),
    };
    Ok(Arc::new(config))
}

/// The server name a sender sends. AirDrop peers have none, and receivers
/// don't check it.
pub fn server_name() -> ServerName<'static> {
    ServerName::try_from("airdrop.local").unwrap()
}

/// Accepts any server certificate, self-signed included (TLS-2).
#[derive(Debug)]
struct AnyServer(WebPkiSupportedAlgorithms);

impl ServerCertVerifier for AnyServer {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_any_tls12_signature(message, cert, dss, &self.0)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_any_tls13_signature(message, cert, dss, &self.0)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.supported_schemes()
    }
}

fn verify_any_tls12_signature(
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
    algorithms: &WebPkiSupportedAlgorithms,
) -> Result<HandshakeSignatureValid, rustls::Error> {
    let standard = verify_tls12_signature(message, cert, dss, algorithms);
    match standard {
        Ok(valid) => Ok(valid),
        Err(error) => verify_legacy_rsa_signature(message, cert, dss.scheme, dss.signature(), false)
            .ok_or(error),
    }
}

fn verify_any_tls13_signature(
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
    algorithms: &WebPkiSupportedAlgorithms,
) -> Result<HandshakeSignatureValid, rustls::Error> {
    let standard = verify_tls13_signature(message, cert, dss, algorithms);
    match standard {
        Ok(valid) => Ok(valid),
        Err(error) => verify_legacy_rsa_signature(message, cert, dss.scheme, dss.signature(), true)
            .ok_or(error),
    }
}

/// Some older Apple devices (an iPhone on iOS 15.8 or an iPad on iOS 12)
/// still send a self-signed certificate with a 1024-bit RSA key. The ring
/// provider rustls uses only verifies RSA keys of 2048 bits and more, so the
/// handshake signature of such a peer fails with `BadSignature`. Verify that
/// signature with the `rsa` crate instead; the proof of possession is still
/// checked, and every other key and scheme stays on rustls's own verification.
fn verify_legacy_rsa_signature(
    msg: &[u8],
    cert: &CertificateDer<'_>,
    scheme: SignatureScheme,
    signature: &[u8],
    tls13: bool,
) -> Option<HandshakeSignatureValid> {
    use rsa::pkcs8::DecodePublicKey;
    use rsa::signature::Verifier;
    use rsa::traits::PublicKeyParts;

    let parsed = rustls::server::ParsedCertificate::try_from(cert).ok()?;
    let key =
        rsa::RsaPublicKey::from_public_key_der(parsed.subject_public_key_info().as_ref()).ok()?;
    if key.n().bits() != 1024 {
        return None;
    }
    let verified = match scheme {
        SignatureScheme::RSA_PSS_SHA256 => verify_pss::<sha2::Sha256>(&key, msg, signature),
        SignatureScheme::RSA_PSS_SHA384 => verify_pss::<sha2::Sha384>(&key, msg, signature),
        SignatureScheme::RSA_PSS_SHA512 => verify_pss::<sha2::Sha512>(&key, msg, signature),
        SignatureScheme::RSA_PKCS1_SHA256 if !tls13 => rsa::pkcs1v15::Signature::try_from(signature)
            .map(|signed| rsa::pkcs1v15::VerifyingKey::<sha2::Sha256>::new(key.clone()).verify(msg, &signed).is_ok())
            .unwrap_or(false),
        SignatureScheme::RSA_PKCS1_SHA384 if !tls13 => rsa::pkcs1v15::Signature::try_from(signature)
            .map(|signed| rsa::pkcs1v15::VerifyingKey::<sha2::Sha384>::new(key.clone()).verify(msg, &signed).is_ok())
            .unwrap_or(false),
        SignatureScheme::RSA_PKCS1_SHA512 if !tls13 => rsa::pkcs1v15::Signature::try_from(signature)
            .map(|signed| rsa::pkcs1v15::VerifyingKey::<sha2::Sha512>::new(key.clone()).verify(msg, &signed).is_ok())
            .unwrap_or(false),
        _ => false,
    };
    verified.then(HandshakeSignatureValid::assertion)
}

fn verify_pss<D>(key: &rsa::RsaPublicKey, msg: &[u8], signature: &[u8]) -> bool
where
    D: sha2::digest::Digest + sha2::digest::FixedOutputReset,
{
    use rsa::signature::Verifier;
    let Ok(signature) = rsa::pss::Signature::try_from(signature) else {
        return false;
    };
    rsa::pss::VerifyingKey::<D>::new(key.clone())
        .verify(msg, &signature)
        .is_ok()
}
