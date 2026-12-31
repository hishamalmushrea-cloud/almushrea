# AndCode Self-Dev — تطبيق قابل للتطوير الذاتي

نحوّل AndCode إلى تطبيق **يطوّر نفسه**: تثبّت نسخة تأسيسية (APK) مرة واحدة، ثم تطلب منه
بالعربية أو الإنجليزية إضافة ميزة أو تعديل أداة، فيقوم النظام داخلياً بتحليل الطلب،
وتصميم التعديل، وكتابة حزمة الميزة، وفحصها واختبارها، وتفعيلها **دون إعادة بناء APK أو
إعادة تثبيته** — مع إمكانية التراجع الفوري عن أي تحديث.

> Turn AndCode into a self-developing app: install a foundation APK once, then ask in
> Arabic or English for new features or changes. The in-app Self-Development Agent plans,
> generates a checksummed dynamic feature package, validates and smoke-tests it, and
> activates it atomically — no APK reinstall, fully offline-capable, with rollback.

## الحالة (بصدق)

- **النواة (core-engine) مكتملة ومختبَرة فعلياً هنا**: 76/76 اختباراً ناجحاً، ودورة
  تطوير حيّة عبر عمليتين منفصلتين (تطوير الميزة ثم "إعادة تشغيل" والمميزات ما زالت مفعّلة).
  شغّل: `./scripts/run-core-tests.sh demo`
- **تطبيق Android التأسيسي** (`app/`) كود كامل (Compose) لكن لم يُبنَ في بيئة التطوير هذه
  لأن الشبكة هنا لا تسمح بالوصول إلى مستودعات Android/Gradle — التفاصيل في
  [`docs/DELIVERY.md`](docs/DELIVERY.md). ابنِه بنفسك بـ `./gradlew :app:assembleDebug`.
- المشروع الأصلي AndCode دُقّق بالكامل (منبع الأدلة في [`docs/AUDIT.md`](docs/AUDIT.md))
  ونقاط دمجه موثقة في [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) §7 — توجد إضافة
  وحدات/مسارات فقط، دون حذف أي وظيفة قائمة.

## جرّب الآن (بدون Android)

```bash
./scripts/setup-toolchain.sh     # يجهّز JDK + Kotlin إن لم يكونا مثبّتين
./scripts/run-core-tests.sh demo # اختبارات + عرض حي: يطوّر مدير ملفات وحاسبة وملاحظات
                                 # ثم "يعيد تشغيل التطبيق" ويجدها كلها مفعّلة
```

في العرض الحي سترى طلباً مثل:
«أضف مدير ملفات متقدماً، مع إمكانية البحث والفرز والنسخ والنقل» يُنفَّذ كاملاً داخل
العملية، بينما طلب «أضف صلاحية CAMERA جديدة وعدّل AndroidManifest.xml» يُصنَّف صراحةً
بأنه يحتاج APK جديداً — النظام لا يدّعي ما لا يستطيع.

## ابنِ التطبيق (على جهازك)

متطلبات: JDK 17 وAndroid SDK (platform 35). ثم:

```bash
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## كيف يعمل

1. **النواة الأساسية** (داخل APK): إدارة السجلّ والإصدارات والصلاحيات والسلامة والتدقيق.
2. **محرك الميزات الديناميكية**: الميزات حزم JSON موقّعة بالبصمة (sha256) تصف واجهة
   إعلانية (Declaration UI) وأفعالاً مقيدة وأدوات مسجّلة — بلا تنفيذ كود عشوائي.
3. **وكيل التطوير الذاتي**: طلب بلغة طبيعية ← خطة وتصنيف (ديناميكي أم يحتاج APK) ←
   توليد الحزمة ← مساحة عمل معزولة ← تحقق كامل ← اختبار دخاني ← تفعيل ذرّي،
   مع rollback عند الحاجة. يعمل دون إنترنت؛ ومزوّد ذكاء اصطناعي اختياري يضبطه المستخدم
   يمرّ مخرجه بالبوابات نفسها قبل أي تفعيل.

حدود واضحة: صلاحيات/مكونات Android جديدة وتعديلات نواة Kotlin تحتاج APK جديداً —
المصنّف يكتشفها ويشرحها. أماناً: قائمة صلاحيات مغلقة، عزل مسارات، ميزانيات تنفيذ،
حجر تلقائي بعد 3 أعطال، وسجل تدقيق بسلسلة تجزئة كاشفة للعبث.

## البنية

```
core-engine/   المحرك النقي (Kotlin/JVM بلا أي اعتماديات): JSON، سجلّ، تحقق، تنفيذ معزول، وكيل
app/           تطبيق Android التأسيسي (Compose) + واجهة إدارة التطوير الذاتي
features/      حزم ميزات مولّدة فعلياً: file-manager-lite, calculator-lite, notes-quick
docs/          AUDIT.md · ARCHITECTURE.md · DELIVERY.md
scripts/       تجهيز الأدوات وتشغيل الاختبارات والعرض الحي
```

التفاصيل الكاملة والقيود في [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) و
[`docs/DELIVERY.md`](docs/DELIVERY.md).
