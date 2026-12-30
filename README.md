# طَلْق (Talq) — تطبيق أندرويد

غلاف أندرويد (WebView + ميزات أصلية) لتطبيق **طَلْق** يستضيف واجهة الويب المنشورة من مستودع [`knkalif-code/French-learn-`](https://github.com/knkalif-code/French-learn-).

## البنية
- `app/src/main/java/com/knkalif/frenchlearn/`:
  - `MainActivity.kt`: شاشة WebView الرئيسية وجسر JavaScript (`AndroidBridge`).
  - `AuthCallbackActivity.kt` و`OAuthBridge.kt`: معالجة تسجيل الدخول عبر `talq://auth`.
  - `FloatingCardService.kt`: خدمة البطاقة العائمة للمراجعة فوق التطبيقات الأخرى.
  - `BubbleAlarmReceiver.kt` و`ActiveHoursPolicy.kt`: جدولة التذكيرات ضمن ساعات النشاط.
  - `HourlyWordWorker.kt` و`WordQueueRepository.kt`: طابور الكلمات اليومي وتحديثه.
  - `NotificationActionReceiver.kt`: معالجة أزرار الإشعارات.
- `app/src/main/AndroidManifest.xml`: الأذونات والخدمات والمستقبلات.
- `app/src/main/res/mipmap-*/ic_launcher.png`: أيقونات التطبيق بجميع الكثافات.
- `app/build.gradle.kts` / `build.gradle.kts` / `settings.gradle.kts` / `gradle.properties`: إعدادات Gradle (JDK 17، Gradle 8.7، `compileSdk 34`, `minSdk 26`).

## البناء (GitHub Actions)
ملف [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) يبني APK تجريبي (`gradle assembleDebug`) مباشرة من ملفات المشروع المصدرية ويرفعه كـ Artifact باسم `talq-apk` عند كل `push` إلى `main` أو عند التشغيل اليدوي.

## النسخة الحالية
- `versionCode`: `18` (`versionName`: `"18.0"`)
- الحزمة: `com.knkalif.frenchlearn`