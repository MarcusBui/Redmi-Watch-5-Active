# Redmi Watch 5 Active — Companion (hướng Gadgetbridge protobuf)

App Android kết nối và quản lý **Redmi Watch 5 Active** bằng giao thức
protobuf qua Bluetooth Classic (SPP), theo đúng cách mà
[Gadgetbridge](https://gadgetbridge.org/) đã làm. Đây là **khung v0.1.0**:
kết nối SPPv2 + auth + đồng bộ giờ + pin / thông tin máy + realtime
bước chân / nhịp tim đã có code; thông báo, đồng bộ hoạt động, thời tiết,
danh bạ, mặt đồng hồ còn là TODO có ghi rõ trong code.

## Nói trước cho rõ

- Đây **không phải app chính thức của Xiaomi**. App chính thức duy nhất
  vẫn là **Mi Fitness** (`com.xiaomi.wearable`).
- Xiaomi không có SDK/API công khai cho bên thứ ba. Đồng hồ chạy HyperOS
  RTOS nên **không cài app bên thứ ba lên đồng hồ được** — app này chạy
  trên điện thoại, nói chuyện với đồng hồ qua Bluetooth.
- Code này đứng trên vai Gadgetbridge (mã nguồn mở, AGPL-3.0). File
  `app/src/main/proto/xiaomi.proto` được copy nguyên văn từ Gadgetbridge
  (kèm header bản quyền gốc). Toàn bộ project này cũng phát hành theo
  **AGPL-3.0** — nếu bồ fork / sửa / phát hành lại thì phải giữ nguyên
  giấy phép và mở mã nguồn.

## Vì sao chọn hướng này — những gì đã kiểm chứng từ Gadgetbridge

Đọc trực tiếp mã Gadgetbridge mới nhất (clone ngày 02/12/2026):

| Hạng mục | Kết quả |
|---|---|
| Coordinator | `RedmiWatch5ActiveCoordinator` — `ConnectionType.BT_CLASSIC`, experimental, tên Bluetooth khớp `^Redmi Watch 5 Active [0-9A-F]{4}$` |
| Vận chuyển | Bluetooth Classic SPP, UUID `00001101-0000-1000-8000-00805F9B34FB`. **Không phải BLE.** |
| Gói tin | SPPv2 (PR #4118): preamble `A5 A5`, header 8 byte LE, type 1=ACK / 2=SESSION_CONFIG / 3=DATA, CRC-16/ARC (poly `0x8005`) |
| Kênh DATA | protobuf = 1 (mã hoá sau auth), data = 2 (plain), activity = 5 (mã hoá). Opcode plain = 1, encrypted = 2 |
| Session config | version `01.00.00`, max packet 64512, TX window 32, timeout 10000 ms |
| Auth | Command type 1; `CMD_SEND_USERID=5`, `CMD_NONCE=26`, `CMD_AUTH=27`. Khoá phiên sinh bằng HMAC-SHA256 với nhãn `"miwear-auth"`, chia thành decryptionKey / encryptionKey / decryptionNonce / encryptionNonce. Sau auth, protobuf mã hoá **AES/CTR/NoPadding với IV = chính key** (quirk của giao thức, đã giữ đúng trong `XiaomiAuth`) |
| Proto | `xiaomi.proto` (proto2, 974 dòng): `Command {type, subtype, auth, system, health, notification, weather, schedule, music, phonebook, ...}` |
| Command type | Auth 1, System 2, Watchface 4, Notification 7, Health 8, Weather 10, Calendar 12, Schedule 17, Music 18, Phonebook 21, DataUpload 22 |
| System subtype | BATTERY 1, DEVICE_INFO 2, CLOCK 3, FIND_WATCH 18, DEVICE_STATE_GET 78, DEVICE_STATE 79 |
| Health subtype | REALTIME_STATS_START 45, STOP 46, EVENT 47 (trả `RealTimeStats {steps, calories, heartRate, ...}`) |
| Tính năng Gadgetbridge đã làm cho dòng này | Auth/mã hoá, set giờ, device info, pin/trạng thái, nhạc, thông báo, danh bạ (Watch 5 Active có), world clock, báo thức, nhắc nhở, mặt đồng hồ, tập luyện, tìm điện thoại/đồng hồ, lịch, đồng bộ hoạt động (một phần), thời tiết, cài đặt sức khoẻ… |

## Bước 0 bắt buộc: lấy auth key từ Mi Fitness

Đồng hồ dòng này **bắt buộc server pairing**: phải ghép nối lần đầu bằng
Mi Fitness, key do server Xiaomi cấp, **không tự sinh key local được**.

1. Cài **Mi Fitness**, đăng nhập tài khoản Xiaomi, ghép nối đồng hồ, để
   nó đồng bộ xong một lần.
2. Lấy auth key 32 ký tự hex bằng **một** trong các cách mà Gadgetbridge
   ghi lại (xem chi tiết tại
   <https://gadgetbridge.org/basics/pairing/huami-xiaomi-server/>):
   - **Không root, dễ nhất:** đọc log của Mi Fitness trên bộ nhớ máy:
     `/sdcard/Android/data/com.xiaomi.wearable/files/log/*.log`, tìm các
     trường `encryptKey` / `token` / `authKey` / `huamiAuthKey`, lấy key
     32 hex xuất hiện cuối file nhất. Lệnh mẫu:
     `grep -Eo '(encryptKey|token|authKey|huamiAuthKey)[":= ]+[[:xdigit:]]{32}' /sdcard/Android/data/com.xiaomi.wearable/files/log/*.log`
   - **Hoặc:** dùng project **Xiaomi Cloud Tokens Extractor** (đăng nhập
     tài khoản Xiaomi trên máy tính, nó lấy key cho mọi thiết bị BLE đã
     liên kết).
   - **Máy đã root:** đọc DB `com.xiaomi.wearable/databases/device_db`,
     `select detail from device` — trong JSON có `auth_key`.
3. **Đừng unpair đồng hồ khỏi Mi Fitness** (unpair sẽ huỷ key), cũng đừng
   hard reset đồng hồ (đổi MAC + huỷ key). Chỉ cần gỡ quyền / gỡ app Mi
   Fitness sau khi đã lấy key, để nó khỏi tranh kết nối với app này.
4. Pair đồng hồ trong **Cài đặt Bluetooth của Android** trước (Gadgetbridge
   cũng yêu cầu bước này khi gặp lỗi kết nối).

## Cách dùng app

1. Mở app, nhập auth key 32 hex vào ô (lưu bằng EncryptedSharedPreferences,
   không log ra đâu).
2. Bấm **Kết nối**. App sẽ: mở socket SPP → gửi SessionConfig SPPv2 →
   gửi `CMD_NONCE` → nhận WatchNonce → kiểm tra HMAC → gửi `CMD_AUTH` →
   đồng bộ giờ, hỏi DeviceInfo / pin / trạng thái, bật realtime stats.
3. Màn hình chính hiện pin, bước chân, nhịp tim (realtime), thông tin máy
   và nhật ký gói tin để debug.
4. Nút **Tìm đồng hồ** gửi System `FIND_WATCH` (subtype 18).

## Cấu trúc code

```
app/src/main/proto/xiaomi.proto        # copy nguyên văn từ Gadgetbridge
app/src/main/java/vn/bui/watch5active/
  MainActivity.kt                      # UI Compose: key, kết nối, pin/bước/HR, log
  data/AuthKeyStore.kt                 # lưu auth key mã hoá
  protocol/SppV2.kt                    # framing SPPv2 + CRC-16/ARC + session config
  protocol/XiaomiAuth.kt              # handshake HMAC + AES-CCM (V1) + AES/CTR (V2)
  service/ClassicConnection.kt         # socket SPP/RFCOMM, tách stream thành gói, ACK
  service/WatchService.kt              # foreground service, dispatch Command, set giờ, realtime
  service/WatchNotificationListener.kt # khung đẩy thông báo (TODO map protobuf)
```

Đối chiếu Gadgetbridge:

| File này | Tương ứng Gadgetbridge |
|---|---|
| `protocol/SppV2.kt` | `XiaomiSppPacketV2.java` + `XiaomiSppProtocolV2.java` |
| `protocol/XiaomiAuth.kt` | `XiaomiAuthService.java` |
| `service/ClassicConnection.kt` | `XiaomiSppSupport.java` + `XiaomiConnectionSupport.java` |
| `service/WatchService.kt` | `XiaomiSupport.java` + `XiaomiSystemService.java` + `XiaomiHealthService.java` |
| `MainActivity.kt` | (UI mới, gọn cho 1 thiết bị) |

## Build

```bash
./gradlew assembleDebug --no-daemon
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Yêu cầu: JDK 17, Android SDK 34. Workflow CI có sẵn ở
`.github/workflows/build-android-apk.yml` (build debug APK, upload artifact).

> Lưu ý như mọi repo khác của bồ: GitHub App (Meta Muse AI) hiện thiếu quyền
> Workflows nên **không đẩy được file workflow qua MCP** — file đã có sẵn
> trong project, bồ tạo repo rồi dán tay file này lên github.com, hoặc báo
> mình sau khi đã cấp quyền Workflows.

## Chưa làm / chưa kiểm chứng (nói thẳng)

- **Chưa kiểm chứng trên đồng hồ thật.** Code SPPv2/auth được port và đối
  chiếu từng hằng số với Gadgetbridge, nhưng chưa có lần kết nối thật nào
  với Redmi Watch 5 Active. Lần chạy đầu tiên cần bồ cầm đồng hồ + key thật.
- **Thông báo chưa gửi được:** `WatchNotificationListener` mới log, chưa
  map sang `XiaomiProto.Notification` (type 7) — cần đọc
  `XiaomiNotificationService.java` rồi làm tiếp.
- **Chưa có:** đồng bộ hoạt động quá khứ (Activity fetch), thời tiết,
  danh bạ, lịch, báo thức, mặt đồng hồ, OTA firmware. Các service này đã
  có sẵn mẫu trong Gadgetbridge (`services/Xiaomi*Service.java`), làm theo
  thứ tự: thông báo → đồng bộ hoạt động → thời tiết → danh bạ.
- Build local trên máy này **không chạy được Gradle**: daemon bị chặn TCP
  loopback (`Could not connect to the Gradle daemon`, lỗi đã biết từ các
  project Android trước) và wrapper không tải được Gradle 8.7 do SSL
  (`Unsupported or unrecognized SSL message`). Kiểm chứng thật qua CI sau
  khi đẩy repo.
- **Đã kiểm chứng local phần lõi SPPv2** (02/12/2026, bằng kotlinc
  standalone, không qua Gradle): encode/decode session config (29 byte,
  đúng preamble `a5a5` + opcode 1), data packet roundtrip, byte hỏng thì
  CRC bắt được, ACK roundtrip, CRC payload rỗng = 0 — **ALL TESTS PASSED**.
  Test này cũng có sẵn dạng JUnit ở `app/src/test/.../SppV2Test.kt`,
  chạy bằng `./gradlew testDebugUnitTest` trên CI.

## Giấy phép

AGPL-3.0 (theo Gadgetbridge). Xem `LICENSE`.
