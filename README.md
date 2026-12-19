# هوشیار دش‌کم (Hoshyar Dashcam)

نرم‌افزار **کاملاً رایگان و متن‌باز** اندروید برای مشاهده و مدیریت دوربین‌های خودرو (دش‌کم) از طریق وای‌فای — جایگزینی برای برنامه‌هایی مثل Viidure، با امکانات بیشتر و **بدون لایسنس، بدون تبلیغات و بدون حساب کاربری**.

## امکانات

| امکان | توضیح |
|---|---|
| تشخیص خودکار دوربین | Novatek (192.168.1.254)، دوربین‌های Viidure با App API (192.168.169.1)، HiSilicon / HiDvr (192.168.0.1) و حالت عمومی RTSP/HTTP. آدرس گیت‌وی وای‌فای هم خودکار امتحان می‌شود |
| اتصال یک‌لمسی | وصل شدن به وای‌فای دوربین از داخل برنامه (اندروید ۱۰ به بالا) و هدایت ترافیک به وای‌فای بدون اینترنت دوربین |
| پخش زنده | RTSP (TCP/UDP) و MJPEG، حالت کم‌تأخیر، تمام‌صفحه، امتحان خودکار چند آدرس پخش |
| کنترل از راه دور | شروع/توقف ضبط، عکس‌برداری با دوربین، عکس از تصویر زنده روی گوشی |
| فایل‌های کارت حافظه | دسته‌بندی عادی/رویداد(قفل)/پارک/عکس، پیش‌نمایش، تشخیص لنز جلو/عقب، انتخاب گروهی |
| دانلود | صف دانلود با نمایش سرعت، ادامه دانلود قطع‌شده (Range)، دانلود خودکار فیلم‌های تصادف |
| پخش‌کننده | سرعت ۰٫۲۵× تا ۸×، حرکت فریم‌به‌فریم، عکس از فریم، پخش مستقیم از کارت دوربین |
| تایم‌لاین | همه ویدیوهای یک روز روی یک محور زمانی، پخش پشت‌سرهم، کشیدن و زوم روی تایم‌لاین، رنگ جدا برای رویداد و پارک، پرش به رویداد بعدی، انتخاب دوربین جلو/عقب؛ برای فایل‌های گوشی و کارت دوربین |
| GPS | استخراج مسیر GPS از فیلم‌های Novatek و فایل‌های NMEA، نمایش روی نقشه همگام با ویدیو، سرعت، مسافت، خروجی GPX |
| نقشه آفلاین | نقشه برداری Mapsforge که روی خود گوشی رسم می‌شود؛ بدون اینترنت و هنگام اتصال به دوربین هم کار می‌کند. دانلود نقشه ایران و کشورهای همسایه (ترکیه، عراق، ارمنستان، آذربایجان، ترکمنستان، افغانستان، پاکستان و کشورهای حاشیه خلیج فارس) از داخل برنامه، با قابلیت توقف و ادامه یا وارد کردن هر فایل .map |
| تنظیمات دوربین | کیفیت، ضبط حلقه‌ای، G-sensor، صدا و…، تنظیم ساعت، فرمت کارت (با دو مرحله تأیید) |
| گالری | اشتراک‌گذاری، ذخیره در گالری گوشی، حذف |
| عیب‌یابی | ارسال درخواست دستی به دوربین و گزارش کامل تشخیص، برای افزودن پشتیبانی دوربین‌های جدید |
| زبان | فارسی (راست‌به‌چپ) و انگلیسی |

## نصب

فایل APK آماده:

- `app/build/outputs/apk/release/app-release.apk` (حدود ۴ مگابایت)

آن را روی گوشی کپی و نصب کنید (نصب از منابع ناشناس باید مجاز باشد). حداقل اندروید ۷ (API 24).

## ساخت از سورس

نیازمندی‌ها: Android SDK (compileSdk 37.1) و JDK 17 یا بالاتر.

```powershell
.\gradlew.bat assembleRelease
```

## استفاده

1. وای‌فای دوربین را روشن کنید و گوشی را به آن وصل کنید (یا در برنامه «اتصال به وای‌فای دوربین» را بزنید).
2. «اتصال به دوربین» را بزنید.
3. اگر دوربین پیدا نشد: در تنظیمات، IP یا پروتکل را دستی وارد کنید و صفحه «عیب‌یابی» را ببینید.

## وضعیت پشتیبانی پروتکل‌ها

- **Novatek**: فرمان‌های `?custom=1&cmd=NNNN` بر اساس مستندات جامعه کاربران (dashcamtalk). روی یک دوربین شبیه‌سازی‌شده آزمایش شده است.
- **Viidure / App API** (`/app/...`): نام فرمان‌ها بر اساس بهترین اطلاعات موجود است و با دوربین واقعی تأیید نشده؛ پارس پاسخ‌ها انعطاف‌پذیر نوشته شده.
- **HiSilicon (HiDvr)**: آدرس پخش زنده `rtsp://IP:554/livestream/1` و دانلود مستقیم فایل مستند است؛ نام CGIها بهترین برداشت است.
- **عمومی**: هر دوربینی که RTSP یا فهرست فایل HTML داشته باشد.

اگر دوربین شما کامل کار نکرد، خروجی صفحه «عیب‌یابی» (دکمه کپی) را همراه مدل دوربین ثبت کنید تا پشتیبانی آن اضافه شود.

### محدودیت‌های شناخته‌شده

- تا وقتی به وای‌فای دوربین وصل هستید، کل برنامه از همان شبکه استفاده می‌کند و نقشه آنلاین بار نمی‌شود. برای دیدن نقشه در این حالت، از «تنظیمات ← نقشه‌های آفلاین» یک نقشه آفلاین نصب کنید (یک بار، با اینترنت).
- نسخه release با کلید debug امضا شده است. برای نصب مستقیم مشکلی ندارد، ولی برای انتشار در فروشگاه باید با کلید خودتان امضا شود.

## مجوز

MIT — استفاده، تغییر و انتشار آزاد. فایل [LICENSE](LICENSE) را ببینید.
کتابخانه‌ها: AndroidX/Compose، Media3 ExoPlayer، OkHttp، Coil، osmdroid (Apache 2.0)، Mapsforge و osmdroid-mapsforge (LGPLv3). داده‌های نقشه © مشارکت‌کنندگان OpenStreetMap (ODbL)؛ فایل‌های نقشه آفلاین از download.mapsforge.org.

---

## English

**Hoshyar Dashcam** is a free, open-source Android viewer for Wi-Fi dashcams (a Viidure-style app with more features, no license, no ads).
Features: auto-detection (Novatek, Viidure App API, HiSilicon HiDvr, generic RTSP/HTTP), one-tap Wi-Fi join with network binding, low-latency RTSP/MJPEG live view, remote record/photo, SD card browser with categories and thumbnails, resumable batch downloads, auto-download of event clips, player with 0.25×–8× speed and frame stepping, day timeline (back-to-back playback, scrub/zoom, event markers, front/rear), GPS route synced to the video with GPX export, offline vector maps (Mapsforge; download Iran and its neighbors in-app or import any .map) that work without internet and while connected to the camera, camera settings / clock sync / SD format, gallery, diagnostics, Persian & English UI.

Build: `gradlew assembleRelease` (compileSdk 37.1, JDK 17+). License: MIT (Mapsforge libraries: LGPLv3; map data © OpenStreetMap contributors, ODbL).
