# Cloud Saver

App Android lưu tệp thẳng vào iCloud Drive và mở tệp có sẵn trên đó, dùng chung với iPhone, iPad và Mac.
*Android app that saves files straight to iCloud Drive and opens the ones already there.*

Độc lập với MCP server ở thư mục gốc. *Independent of the MCP server in the repository root.*

## Cách dùng / Usage

1. Mở app, bấm **Đăng nhập iCloud**, đăng nhập trên trang của Apple và chọn tin cậy trình duyệt.
2. Chọn thư mục đích (mặc định là gốc iCloud Drive).
3. Ở app bất kỳ: **Chia sẻ → Lưu vào iCloud Drive**. Hoặc bấm **Chọn tệp để tải lên** trong app.
4. **Xem tệp trên iCloud Drive**: chạm vào tệp để mở; nút ⋮ để lưu về máy hoặc chia sẻ.
5. **Tìm nhanh**: nút 🔍 trong màn hình xem tệp; gõ một phần tên, không cần dấu.
6. **Sắp xếp** theo tên, ngày cập nhật, ngày tạo, kích thước hoặc loại tệp; app nhớ lựa chọn. Thư mục luôn đứng trước.
7. **Xem ảnh trên iCloud Photos**: lưới ảnh mới nhất trước; chạm để xem toàn màn hình, vuốt sang ảnh khác, chụm hoặc chạm hai lần để phóng to; lưu về máy hoặc chia sẻ từ nút ⋮.
8. **Tải ảnh lên** iCloud Photos hoặc iCloud Drive; cũng có trong menu Chia sẻ của ảnh: **Lưu vào iCloud Photos**.

Mất mạng thì tệp nằm trong hàng đợi và tự tải lên sau. Trùng tên thì không ghi đè.

## Giới hạn / Limitations

| | |
|---|---|
| API không chính thức / Private API | Apple không có API iCloud Drive cho Android. App gọi API web mà icloud.com dùng; Apple có thể đổi bất cứ lúc nào. |
| Phiên hết hạn / Session expiry | Khi Apple yêu cầu, app báo để đăng nhập lại; tệp đang chờ được giữ nguyên. |
| Advanced Data Protection | Phải bật “Truy cập dữ liệu iCloud trên web” và duyệt trên thiết bị Apple; quyền này ngắn hạn nên phải duyệt lại thường xuyên. |
| Không đồng bộ / No sync | Tệp mở ra là bản sao chỉ đọc; sửa xong phải lưu lại lên iCloud, thành tệp mới. |
| Sắp xếp thư mục / Sorting folders | iCloud chỉ cho biết ngày tạo của thư mục; xếp theo tiêu chí khác thì thư mục xếp theo tên. |
| Ảnh HEIC / HEIC photos | App không ghi lại được HEIC, nên ảnh HEIC có vị trí bị giữ lại khi bật “Xóa vị trí GPS”. |
| Xem ảnh / Viewing photos | Chỉ thư viện cá nhân: chưa có album, thư viện dùng chung và phần video của Live Photo; ảnh bị ẩn không hiện. Video được tải về rồi mở bằng ứng dụng khác. |
| Tìm kiếm / Search | Chỉ tìm theo tên, không tìm trong nội dung. Lần đầu app phải quét hết các thư mục. |
| Pages, Numbers, Keynote | Android thường không có ứng dụng mở được; tài liệu dạng gói được tải về dưới dạng .zip. |
| Thư mục được chia sẻ / Shared folders | Xem được, nhưng không chọn làm nơi lưu được. |
| Mất mạng đúng bước cuối | Tệp có thể bị lưu hai bản (không mất tệp). |
| iCloud Trung Quốc (icloud.com.cn) | Chưa hỗ trợ. |

## Bảo mật / Security

- App không đọc mật khẩu Apple; chỉ dùng cookie phiên do WebView giữ trong vùng riêng của app.
- Không có máy chủ trung gian: tệp đi thẳng từ điện thoại tới Apple.
- App chỉ gửi dữ liệu qua HTTPS tới `icloud.com`, `icloud-content.com` và `apple.com`, kể cả khi bị chuyển hướng.
- Ảnh được chọn qua trình chọn ảnh của Android: app không có quyền đọc thư viện ảnh.
- Vị trí GPS bị xóa khỏi bản tải lên (mặc định bật) rồi kiểm tra lại; ảnh không chắc đã sạch thì không gửi. Chỉ áp dụng cho **Tải ảnh lên** và **Lưu vào iCloud Photos**; đường **Lưu vào iCloud Drive** và **Chọn tệp** giữ nguyên tệp gốc.
- Khi chia sẻ ảnh từ iCloud Photos, vị trí GPS cũng bị xóa (theo cùng tùy chọn); ảnh HEIC có vị trí được chia sẻ bằng bản JPEG đã xóa vị trí. Video không xóa được vị trí nên app hỏi trước. **Lưu về máy** giữ nguyên bản gốc.
- Ảnh đã xem nằm trong vùng riêng của app: đăng xuất là xóa hết, bản cũ hơn 7 ngày bị xóa khi mở lại màn hình ảnh. App không hỏi iCloud về vị trí chụp; nội dung màn hình ảnh và tệp bị ẩn khỏi danh sách ứng dụng gần đây (Android 13 trở lên).
- Log không ghi tên tệp; màn hình khóa được đặt để không hiện tên tệp; trang đăng nhập không chụp màn hình được.
- Chỉ cài bản **release**. Bản debug cho phép đọc dữ liệu riêng của app qua USB.
- Tắt sao lưu Android cho app, để cookie và tệp đang chờ không rời máy.

## Build

Cần JDK 17+ và Android SDK 36.

```sh
cd cloud-saver
./gradlew :app:assembleRelease   # app/build/outputs/apk/release/app-release.apk
./gradlew test :app:lintDebug
```

- `core/`: giao thức iCloud Drive, Kotlin thuần, test bằng server giả lập.
- `app/`: giao diện, hàng đợi, WorkManager.
