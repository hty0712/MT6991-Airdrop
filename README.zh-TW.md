[English](README.md) | **繁體中文** | [简体中文](README.zh-CN.md)

# MT6991-Airdrop

搭載聯發科 MT6991（天璣 9400+）的一加或 OPPO 裝置，可透過原廠 Wi-Fi 晶片與 Apple 裝置互傳檔案，並在控制中心開啟或關閉 AirDrop。

| 裝置 | 型號 | 狀態 |
| --- | --- | --- |
| 一加平板 2 | OPD2508 | 已測試 |
| 一加 Ace 5 至尊版 | PLC110 | 無線電服務已測試，尚未用 iPhone 實測 |
| OPPO Find X8s | PKT110 | 尚未在實機測試 |
| OPPO Find X8s+ | PLB110 | 尚未在實機測試 |

需要 Root（支援 `/data/adb/service.d` 開機腳本）與 LSPosed。目前只用 iPhone 測試過。預編譯的核心模組只適用於核心 `6.6.118-android15-8`。

## 運作方式

- 位於 `/data/adb/o13` 的 Root 服務會載入 `wonder` 與 `mtk_wonder_dev` 核心模組、建立 AWDL 介面並執行 `owly` 守護程式。看門狗負責讓它保持正常，另一支腳本會在傳輸時調整傳送速率。
- App 同時也是 LSPosed 模組，作用範圍是系統分享程式（`com.coloros.oshare`）。它會在分享面板加入 AirDrop 選項、顯示收發的即時活動卡片，並回報真實進度。
- 不會移動 Wi-Fi。AirDrop 跟隨 Wi-Fi：Wi-Fi 在 36–48 時用頻道 44，在 149–161 時用 149（同一個 80 MHz 區塊，無線電不必在兩個頻道間來回切換），Wi-Fi 關閉或在 2.4/6 GHz 時用 149，Wi-Fi 在無法共用的 5 GHz 頻道（DFS 52–144）時改用 2.4 GHz 頻道 6。區塊允許時傳送使用 80 MHz。閒置而 Wi-Fi 在 5 GHz 時，AirDrop 在頻道 6 等待，Wi-Fi 保持全速；一開始搜尋、傳送或接收就切到 44/149（設定 > Wi-Fi >「閒置時保持快速接收」可讓它一直留在 5 GHz）。
- 接收方式與 iPhone 相同：關閉、僅限聯絡人（需要選用的 Apple ID 身份）、所有人 10 分鐘（之後改回僅限聯絡人）。接收關閉時，只有傳送期間才會啟動無線電。
- 接收的檔案存到 `Download/AirDrop`；設定中可以把照片影片和其他檔案分別存到自選資料夾。AirDrop 名稱可以和裝置名稱不同。
- 移除 App 就會移除服務：看門狗發現套件不見後，會在 90 秒後自動清理。App 內的「移除服務」按鈕則會立即清理。

## 安裝

1. 安裝 APK，並在 LSPosed 中啟用模組，作用範圍選系統分享程式。
2. 開啟 App，在設定頁按「安裝」。App 會解開內附的無線電套件並啟動服務。
3. 從 App 或控制中心開關打開 AirDrop。

## 編譯

```
./gradlew assembleDebug
```

需要 Android SDK 36、JDK 17、Gradle 8.13。`app/src/main/radio/package-mt6991.py` 會用 `app/src/main/radio` 裡的腳本重新產生 `app/src/main/assets/radio-mt6991.zip`。

## 目錄結構

- `app/src/main/java` – App、守護程式客戶端與 LSPosed 模組
- `app/src/main/radio` – Root 服務腳本、速率調整工具原始碼、打包腳本
- `app/src/main/assets/radio-mt6991.zip` – 預編譯的無線電套件
- `kernel/mtk_wonder_dev` – 平台裝置墊片模組的原始碼

## 回報問題

在「設定」開啟服務日誌，按「分享診斷報告」，或按「儲存」存到 Download。報告包含 App 日誌、服務與模組日誌、每次傳輸的耗時與速度，以及裝置狀態。裝置名稱、MAC、AWDL 位址、電子郵件、電話與檔名會換成 `iPhone#1a2b3c` 這類代號，同一台裝置代號相同。憑證、私鑰與聯絡人雜湊不會放進報告。

## 授權

GPL-3.0，詳見 `LICENSE`。無線電套件內含第三方元件，各自適用其授權，列於 `NOTICE`。

本軟體會以 Root 身分載入核心模組並修改系統設定，使用風險自負。

## AirDrop 僅限聯絡人（實驗功能）

1. 在「設定」的 Apple ID 身分卡片選取自己從 Mac 匯出的 certificate.pem、key.pem、validation_record.cms。私鑰有加密時輸入私鑰密碼。不要把憑證、私鑰或密碼上傳到 GitHub 或聊天室。
2. 開啟 AirDrop，從 Android 分享選單選擇這個 App 的 AirDrop 目標。對方若使用「僅限聯絡人」，應在通訊錄中存有你的 Apple 帳號電子郵件或電話。一般裝置仍走原有傳送流程。
3. 若要篩選收到的請求，匯入 .vcf 後開啟「只接收聯絡人」。同一 Apple 帳號的裝置也可比對。再次匯入會取代舊清單。建議使用含國碼的電話。
4. 請確認篩選顯示「運作中」。此功能比對來自傳送端的資料，沒有驗證 Apple 的簽章。系統不支援篩選或篩選程序停止時，原服務仍可能收到陌生人的請求，接受前請核對來源。
5. 「移除身份和聯絡人」會清除 App 內的身分和通訊錄雜湊，原始匯出檔需自行保管。解密後的私鑰位於 App 私有目錄，具 root 權限的程序仍可能讀取。

從 Mac 匯入身分時，不需要輸入 Apple 帳號密碼。

若要在本機編譯支援聯絡人功能的 APK，請先在 Linux 上安裝 Rust 穩定版和 `gcc-aarch64-linux-gnu`，再從專案根目錄執行以下指令。

    rustup target add aarch64-unknown-linux-musl
    cargo test --locked --manifest-path sender/Cargo.toml
    bash sender/build.sh
    ./gradlew testDebugUnitTest assembleDebug

GitHub Actions 會編譯 arm64 輔助程式，並確認 APK 內的執行檔與編譯結果完全一致。
