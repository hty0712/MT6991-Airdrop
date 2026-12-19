//! A transparent proxy in front of the daemon's AirDrop receiver. ip6tables
//! TPROXY hands it the connections that arrive on the AWDL interface. It
//! presents the Apple ID certificate, optionally lets only contacts through,
//! and adds our validation record to the daemon's replies.

use std::collections::HashSet;
use std::io;
use std::net::{Ipv6Addr, SocketAddr, SocketAddrV6};
use std::os::fd::AsRawFd;
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::Arc;
use std::time::Duration;

use owly_airdrop::driver::tls;
use owly_airdrop::proto::http::{self, BodyDecoder};
use owly_airdrop::proto::plist::{self, Value};
use owly_airdrop::proto::sender::ResponseReader;
use socket2::{Domain, Protocol, Socket, Type};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::time::timeout;
use tokio_rustls::{TlsAcceptor, TlsConnector};

use crate::identity;

/// /Discover and /Ask carry a record and a thumbnail, never this much.
const MAX_PLIST: usize = 8 << 20;
const IDLE: Duration = Duration::from_secs(120);

pub struct Policy {
    pub record: Vec<u8>,
    pub contacts_only: bool,
    pub contacts: HashSet<String>,
}

impl Policy {
    /// Whether a sender with this record may talk to us. The record is not
    /// verified against Apple's signature: this is a filter, not proof.
    pub fn allows(&self, sender: Option<&[u8]>) -> bool {
        if !self.contacts_only {
            return true;
        }
        let Some(sender) = sender else { return false };
        let own = identity::alt_dsid(&self.record);
        if own.is_some() && identity::alt_dsid(sender) == own {
            return true;
        }
        let (emails, phones) = identity::record_hashes(sender);
        // Our own Apple ID on another device: a record without altDsID still
        // carries the same validated email and phone hashes as ours.
        let (own_emails, own_phones) = identity::record_hashes(&self.record);
        emails
            .iter()
            .chain(&phones)
            .any(|h| self.contacts.contains(h) || own_emails.contains(h) || own_phones.contains(h))
    }
}

struct Request {
    path: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

fn bad(what: impl ToString) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, what.to_string())
}

async fn fill<S: AsyncRead + Unpin>(stream: &mut S, buf: &mut Vec<u8>) -> io::Result<()> {
    let mut chunk = vec![0; 16 << 10];
    let n = timeout(IDLE, stream.read(&mut chunk)).await.map_err(|_| bad("idle"))??;
    if n == 0 {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    buf.extend_from_slice(&chunk[..n]);
    Ok(())
}

fn framing(name: &str) -> bool {
    ["content-length", "transfer-encoding", "expect"].iter().any(|h| name.eq_ignore_ascii_case(h))
}

/// Takes one complete /Discover or /Ask out of `buf`, reading as needed.
/// `None` means the next request is something else, left in `buf` untouched.
async fn plist_request<S>(stream: &mut S, buf: &mut Vec<u8>) -> io::Result<Option<Request>>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let limits = http::Limits::default();
    let (head, used) = loop {
        if let Some(found) = http::parse_request(buf, &limits).map_err(bad)? {
            break found;
        }
        fill(stream, buf).await?;
    };
    if head.target != "/Discover" && head.target != "/Ask" {
        return Ok(None);
    }
    buf.drain(..used);
    if head.expect_continue {
        stream.write_all(http::CONTINUE).await?;
        stream.flush().await?;
    }
    let mut decoder = BodyDecoder::new(head.body, MAX_PLIST as u64, &limits).map_err(bad)?;
    let mut body = Vec::new();
    while !decoder.is_done() {
        if buf.is_empty() {
            fill(stream, buf).await?;
        }
        let step = decoder.decode(buf).map_err(bad)?;
        body.extend_from_slice(&buf[step.data.clone()]);
        buf.drain(..step.consumed);
        if step.consumed == 0 && !decoder.is_done() {
            fill(stream, buf).await?;
        }
    }
    let headers = head
        .headers
        .iter()
        .filter(|(n, _)| !framing(n))
        .map(|(n, v)| (n.to_string(), v.to_string()))
        .collect();
    Ok(Some(Request { path: head.target, headers, body }))
}

fn dict(body: &[u8]) -> Option<plist::Dict> {
    plist::from_bytes(body, &plist::Limits::default()).ok()?.as_dict().cloned()
}

/// Adds `ReceiverRecordData` to a reply that is a plist dictionary.
fn with_record(body: &[u8], record: &[u8]) -> Vec<u8> {
    match dict(body) {
        Some(mut d) => {
            d.insert("ReceiverRecordData".into(), Value::Data(record.to_vec()));
            plist::to_bytes(&Value::Dict(d))
        }
        None => body.to_vec(),
    }
}

/// One connection from a sender, over any pair of streams.
pub async fn relay<D, U>(down: &mut D, up: &mut U, policy: &Policy) -> io::Result<()>
where
    D: AsyncRead + AsyncWrite + Unpin,
    U: AsyncRead + AsyncWrite + Unpin,
{
    let mut buf = Vec::new();
    let mut asked = false;
    loop {
        let Some(request) = plist_request(down, &mut buf).await? else { break };
        let sender = dict(&request.body)
            .and_then(|d| d.get("SenderRecordData").and_then(|v| v.as_data().map(<[u8]>::to_vec)));
        if !policy.allows(sender.as_deref()) {
            println!("LOG\trefused {}: not a contact", request.path);
            down.write_all(&http::response(401, &[("Connection", "close")], b"")).await?;
            down.shutdown().await?;
            return Ok(());
        }
        let mut headers: Vec<(&str, &str)> =
            request.headers.iter().map(|(n, v)| (n.as_str(), v.as_str())).collect();
        let length = request.body.len().to_string();
        headers.push(("Content-Length", &length));
        up.write_all(&http::post_head(&request.path, &headers)).await?;
        up.write_all(&request.body).await?;
        up.flush().await?;

        // An /Ask waits for the person to answer.
        let mut reader = ResponseReader::new();
        let mut chunk = vec![0; 16 << 10];
        let response = loop {
            let n = timeout(IDLE, up.read(&mut chunk)).await.map_err(|_| bad("no reply"))??;
            if n == 0 {
                break reader.receive_eof().map_err(bad)?;
            }
            if let Some(r) = reader.receive(&chunk[..n]).map_err(bad)? {
                break r;
            }
        };
        let body = if response.status == 200 {
            asked |= request.path == "/Ask";
            with_record(&response.body, &policy.record)
        } else {
            response.body.clone()
        };
        let headers: Vec<(&str, &str)> =
            response.head.headers.iter().filter(|(n, _)| !framing(n)).collect();
        down.write_all(&http::response(response.status, &headers, &body)).await?;
        down.flush().await?;
        println!("LOG\t{} -> {}", request.path, response.status);
    }
    // The upload: only after an accepted /Ask when filtering.
    if policy.contacts_only && !asked {
        down.write_all(&http::response(401, &[("Connection", "close")], b"")).await?;
        down.shutdown().await?;
        return Ok(());
    }
    up.write_all(&buf).await?;
    up.flush().await?;
    tokio::io::copy_bidirectional(down, up).await?;
    Ok(())
}

/// The interface's link-local address and index, from /proc.
pub fn link_local(iface: &str) -> Option<(Ipv6Addr, u32)> {
    let table = std::fs::read_to_string("/proc/net/if_inet6").ok()?;
    table.lines().find_map(|line| {
        let f: Vec<&str> = line.split_whitespace().collect();
        if f.len() != 6 || f[5] != iface || !f[0].starts_with("fe80") {
            return None;
        }
        let address = u128::from_str_radix(f[0], 16).ok()?;
        Some((Ipv6Addr::from(address), u32::from_str_radix(f[1], 16).ok()?))
    })
}

fn listen(port: u16) -> io::Result<TcpListener> {
    let socket = Socket::new(Domain::IPV6, Type::STREAM, Some(Protocol::TCP))?;
    socket.set_only_v6(true)?;
    socket.set_reuse_address(true)?;
    const IPV6_TRANSPARENT: libc::c_int = 75;
    let one: libc::c_int = 1;
    // SAFETY: a valid fd and an int option of the stated size.
    let rc = unsafe {
        libc::setsockopt(
            socket.as_raw_fd(),
            libc::IPPROTO_IPV6,
            IPV6_TRANSPARENT,
            (&raw const one).cast(),
            size_of::<libc::c_int>() as libc::socklen_t,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    socket.bind(&SocketAddr::from((Ipv6Addr::UNSPECIFIED, port)).into())?;
    socket.listen(32)?;
    socket.set_nonblocking(true)?;
    TcpListener::from_std(socket.into())
}

/// Old iOS and macOS AirDrop senders dial 8770 while the daemon's receiver
/// listens on 8771 (the port its SRV record names). Catch both, and forward
/// them to the daemon on its own port.
const AIRDROP_PORTS: [u16; 2] = [8770, 8771];
const DAEMON_PORT: u16 = 8771;

fn rule(op: &str, iface: &str, port: u16) -> bool {
    let mut all = true;
    for dport in AIRDROP_PORTS {
        let ok = Command::new("ip6tables")
            .args(["-w", "-t", "mangle", op, "PREROUTING", "-i", iface, "-p", "tcp", "--dport"])
            .arg(dport.to_string())
            .args(["-j", "TPROXY", "--on-port"])
            .arg(port.to_string())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .is_ok_and(|s| s.success());
        if op != "-D" {
            all &= ok;
        }
    }
    all
}

fn listening(port: u16) -> bool {
    let suffix = format!(":{port:04X}");
    std::fs::read_to_string("/proc/net/tcp6").unwrap_or_default().lines().any(|line| {
        let mut f = line.split_whitespace().skip(1);
        matches!((f.next(), f.nth(1)), (Some(local), Some("0A")) if local.ends_with(&suffix))
    })
}

/// Connects to the daemon's receiver, at the interface address or on loopback.
async fn daemon(iface: &str, port: u16) -> io::Result<TcpStream> {
    let mut addresses = Vec::new();
    if let Some((address, index)) = link_local(iface) {
        addresses.push(SocketAddrV6::new(address, port, 0, index));
    }
    addresses.push(SocketAddrV6::new(Ipv6Addr::LOCALHOST, port, 0, 0));
    let mut last = bad("no address");
    for address in addresses {
        match timeout(Duration::from_secs(2), TcpStream::connect(address)).await {
            Ok(Ok(stream)) => return Ok(stream),
            Ok(Err(e)) => last = e,
            Err(_) => last = bad("timed out"),
        }
    }
    Err(last)
}

/// Keeps the redirect in place only while the daemon is listening and we can
/// reach it, so that a problem here leaves receiving as it was. Returns when
/// the identity is gone (cleared, or the app uninstalled).
async fn guard(dir: &Path, iface: &str, port: u16) {
    let mut reachable = false;
    let mut said = "";
    loop {
        if !dir.join("key.pk8.der").exists() {
            rule("-D", iface, port);
            return;
        }
        let up = listening(DAEMON_PORT);
        reachable = up && (reachable || daemon(iface, DAEMON_PORT).await.is_ok());
        let present = rule("-C", iface, port);
        let state = if reachable {
            if present || rule("-A", iface, port) { "ACTIVE" } else { "NO_RULE" }
        } else {
            if present {
                rule("-D", iface, port);
            }
            if up { "UNREACHABLE" } else { "WAITING" }
        };
        if state != said {
            println!("STATE\t{state}");
            said = state;
        }
        tokio::time::sleep(Duration::from_secs(3)).await;
    }
}

pub async fn run(dir: &Path, iface: &str, port: u16, contacts_only: bool, contacts: &Path) -> Result<(), String> {
    let (identity, record) = identity::load(dir)?;
    let contacts: HashSet<String> = std::fs::read_to_string(contacts)
        .unwrap_or_default()
        .lines()
        .map(str::to_string)
        .collect();
    println!("LOG\tproxy on {port}, contacts only {contacts_only}, {} contact hashes", contacts.len());
    let acceptor = TlsAcceptor::from(tls::server_config(&identity).map_err(|e| e.to_string())?);
    let connector = TlsConnector::from(tls::client_config(None).map_err(|e| e.to_string())?);
    let policy = Arc::new(Policy { record, contacts_only, contacts });
    let listener = listen(port).map_err(|e| format!("listen: {e}"))?;
    println!("READY");
    let iface = iface.to_string();
    let watch = guard(dir, &iface, port);
    tokio::pin!(watch);
    loop {
        let (stream, _) = tokio::select! {
            () = &mut watch => return Ok(()),
            accepted = listener.accept() => accepted.map_err(|e| e.to_string())?,
        };
        // With TPROXY the accepted socket keeps the port the sender dialled.
        let Ok(dialled) = stream.local_addr().map(|a| a.port()) else { continue };
        if dialled == port {
            continue;
        }
        let (acceptor, connector, policy, iface) = (acceptor.clone(), connector.clone(), policy.clone(), iface.clone());
        tokio::spawn(async move {
            let result = async {
                let mut down = timeout(IDLE, acceptor.accept(stream)).await.map_err(|_| bad("idle"))??;
                let stream = daemon(&iface, DAEMON_PORT).await?;
                let mut up = connector.connect(tls::server_name(), stream).await?;
                relay(&mut down, &mut up, &policy).await
            };
            if let Err(e) = result.await {
                println!("LOG\tconnection: {e}");
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;

    const MINE: &[u8] = b"junk<key>ValidatedEmailHashes</key><array><string>aaaa</string></array><key>altDsID</key><string>111.me</string>junk";

    fn policy(contacts_only: bool, contacts: &[&str]) -> Policy {
        Policy { record: MINE.to_vec(), contacts_only, contacts: contacts.iter().map(|s| s.to_string()).collect() }
    }

    fn body(sender: Option<&[u8]>) -> Vec<u8> {
        let mut d = plist::Dict::new();
        d.insert("SenderComputerName".into(), Value::String("x".into()));
        if let Some(s) = sender {
            d.insert("SenderRecordData".into(), Value::Data(s.to_vec()));
        }
        plist::to_bytes(&Value::Dict(d))
    }

    /// A chunked request with Expect, the way Apple devices send them.
    fn chunked(path: &str, body: &[u8]) -> Vec<u8> {
        let mut out = http::post_head(path, &[("Transfer-Encoding", "chunked"), ("Expect", "100-continue")]);
        out.extend(http::chunk(body));
        out.extend(http::chunk(b""));
        out
    }

    /// Runs `requests` through the relay; returns what the sender and the daemon saw.
    async fn run(policy: Policy, requests: Vec<u8>, replies: usize) -> (Vec<u8>, Vec<u8>) {
        let (mut client, mut down) = duplex(1 << 20);
        let (mut up, mut daemon) = duplex(1 << 20);
        let server = tokio::spawn(async move {
            let mut seen = Vec::new();
            let mut chunk = [0; 4096];
            let mut answered = 0;
            loop {
                let n = daemon.read(&mut chunk).await.unwrap_or(0);
                if n == 0 {
                    break;
                }
                seen.extend_from_slice(&chunk[..n]);
                while answered < replies && String::from_utf8_lossy(&seen).matches("POST /").count() > answered {
                    let reply = plist::to_bytes(&Value::Dict(plist::Dict::new()));
                    daemon.write_all(&http::response(200, &[], &reply)).await.unwrap();
                    answered += 1;
                }
            }
            seen
        });
        let proxy = tokio::spawn(async move {
            relay(&mut down, &mut up, &policy).await.ok();
        });
        client.write_all(&requests).await.unwrap();
        let mut got = Vec::new();
        let mut chunk = [0; 4096];
        while let Ok(Ok(n)) = timeout(Duration::from_millis(300), client.read(&mut chunk)).await {
            if n == 0 {
                break;
            }
            got.extend_from_slice(&chunk[..n]);
        }
        client.shutdown().await.unwrap();
        drop(client);
        proxy.await.unwrap();
        (got, server.await.unwrap())
    }

    fn count(hay: &[u8], needle: &[u8]) -> usize {
        hay.windows(needle.len()).filter(|w| *w == needle).count()
    }

    #[tokio::test]
    async fn contact_gets_through_and_receives_our_record() {
        let hash = "b".repeat(64);
        let sender = format!("<key>ValidatedPhoneHashes</key><array><string>{hash}</string></array>");
        let sender = sender.as_bytes();
        let mut requests = chunked("/Discover", &body(Some(sender)));
        requests.extend(chunked("/Ask", &body(Some(sender))));
        requests.extend(http::post_head("/Upload", &[("Content-Length", "11")]));
        requests.extend(b"FILE-BYTES!");
        let (got, seen) = run(policy(true, &[&hash]), requests, 2).await;
        assert_eq!(count(&got, b"HTTP/1.1 100 Continue"), 2);
        assert_eq!(count(&got, b"HTTP/1.1 200"), 2);
        assert_eq!(count(&got, b"ReceiverRecordData"), 2);
        assert_eq!(count(&seen, b"POST /Discover"), 1);
        assert_eq!(count(&seen, b"POST /Ask"), 1);
        assert_eq!(count(&seen, b"POST /Upload"), 1);
        assert_eq!(count(&seen, b"FILE-BYTES!"), 1);
        assert_eq!(count(&seen, b"Expect"), 0);
    }

    #[tokio::test]
    async fn own_apple_id_is_a_contact() {
        let sender: &[u8] = b"<key>altDsID</key><string>111.me</string>";
        let (got, _) = run(policy(true, &[]), chunked("/Discover", &body(Some(sender))), 1).await;
        assert_eq!(count(&got, b"HTTP/1.1 200"), 1);
    }

    #[tokio::test]
    async fn own_hashes_are_a_contact() {
        let hash = "d".repeat(64);
        let mine = format!("<key>ValidatedEmailHashes</key><array><string>{hash}</string></array>");
        let sender = format!("<key>ValidatedPhoneHashes</key><array/><key>ValidatedEmailHashes</key><array><string>{hash}</string></array>");
        let own = Policy { record: mine.into_bytes(), contacts_only: true, contacts: HashSet::new() };
        let (got, _) = run(own, chunked("/Discover", &body(Some(sender.as_bytes()))), 1).await;
        assert_eq!(count(&got, b"HTTP/1.1 200"), 1);
    }

    #[tokio::test]
    async fn strangers_never_reach_the_daemon() {
        let sender: &[u8] = b"<key>ValidatedEmailHashes</key><array><string>cccc</string></array>";
        for body in [body(Some(sender)), body(None), b"not a plist".to_vec()] {
            for path in ["/Discover", "/Ask"] {
                let (got, seen) = run(policy(true, &["bbbb"]), chunked(path, &body), 1).await;
                assert_eq!(count(&got, b"HTTP/1.1 401"), 1);
                assert!(seen.is_empty());
            }
        }
    }

    #[tokio::test]
    async fn upload_without_an_ask_is_refused_when_filtering() {
        let mut requests = http::post_head("/Upload", &[("Content-Length", "4")]);
        requests.extend(b"data");
        let (got, seen) = run(policy(true, &[]), requests, 0).await;
        assert_eq!(count(&got, b"HTTP/1.1 401"), 1);
        assert!(seen.is_empty());
    }

    #[tokio::test]
    async fn everyone_mode_passes_strangers() {
        let (got, _) = run(policy(false, &[]), chunked("/Discover", &body(None)), 1).await;
        assert_eq!(count(&got, b"HTTP/1.1 200"), 1);
        assert_eq!(count(&got, b"ReceiverRecordData"), 1);
    }
}
