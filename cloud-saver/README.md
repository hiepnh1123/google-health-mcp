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

Mất mạng thì tệp nằm trong hàng đợi và tự tải lên sau. Trùng tên thì không ghi đè.

## Giới hạn / Limitations

| | |
|---|---|
| API không chính thức / Private API | Apple không có API iCloud Drive cho Android. App gọi API web mà icloud.com dùng; Apple có thể đổi bất cứ lúc nào. |
| Phiên hết hạn / Session expiry | Khi Apple yêu cầu, app báo để đăng nhập lại; tệp đang chờ được giữ nguyên. |
| Advanced Data Protection | Phải bật “Truy cập dữ liệu iCloud trên web” và duyệt trên thiết bị Apple; quyền này ngắn hạn nên phải duyệt lại thường xuyên. |
| Không đồng bộ / No sync | Tệp mở ra là bản sao chỉ đọc; sửa xong phải lưu lại lên iCloud, thành tệp mới. |
| Sắp xếp thư mục / Sorting folders | iCloud chỉ cho biết ngày tạo của thư mục; xếp theo tiêu chí khác thì thư mục xếp theo tên. |
| Tìm kiếm / Search | Chỉ tìm theo tên, không tìm trong nội dung. Lần đầu app phải quét hết các thư mục. |
| Pages, Numbers, Keynote | Android thường không có ứng dụng mở được; tài liệu dạng gói được tải về dưới dạng .zip. |
| Thư mục được chia sẻ / Shared folders | Xem được, nhưng không chọn làm nơi lưu được. |
| Mất mạng đúng bước cuối | Tệp có thể bị lưu hai bản (không mất tệp). |
| iCloud Trung Quốc (icloud.com.cn) | Chưa hỗ trợ. |

## Bảo mật / Security

- App không đọc mật khẩu Apple; chỉ dùng cookie phiên do WebView giữ trong vùng riêng của app.
- Không có máy chủ trung gian: tệp đi thẳng từ điện thoại tới Apple.
- Tắt sao lưu Android cho app, để cookie và tệp đang chờ không rời máy.

## Build

Cần JDK 17+ và Android SDK 36.

```sh
cd cloud-saver
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew test :app:lintDebug
```

- `core/`: giao thức iCloud Drive, Kotlin thuần, test bằng server giả lập.
- `app/`: giao diện, hàng đợi, WorkManager.
