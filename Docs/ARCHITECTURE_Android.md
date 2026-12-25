# Load Balancer / Android — معماری فنی

> آخرین به‌روزرسانی: 2026-12-25 · استک: Android بومی (Kotlin)

## فهرست

۰-الف خلاصه و نمودار · ۰-ب پورت‌ها · ۰-ج فایل‌های ریشه · ۹ Stack · ۱۰ ساختار · ۱۱ الگوها · ۱۲ قراردادها · ۱۳ امنیت · ۱۴ داده · ۱۵ Cross-cutting · ۱۶ پیکربندی · ۱۷ راه‌اندازی · ۱۸ تست · ۱۹ Build · ۲۰ موجودیت‌های پایه · ۲۱ تفاوت‌های عمدی · ۲۲ شکاف‌ها · ۲۳ تاریخچه

## ۰-الف. خلاصه‌ی فنی و نمودار کلی

| لایه | فناوری | نسخه | نقش |
|---|---|---|---|
| زبان | Kotlin (داخلی AGP)، هدف JVM 17 | — | کل برنامه |
| پلتفرم | Android | min 26 · target/compile 36 | VpnService، ConnectivityManager |
| UI | View بدون XML layout و بدون کتابخانه | — | یک صفحه |
| داده | فایل `usage.json` و SharedPreferences | — | مصرف و تنظیمات |
| سرویس بیرونی | `1.1.1.1` و `8.8.8.8` | — | بررسی اینترنت و DNS عمومی |

برنامه هیچ وابستگی زمان اجرا ندارد و سرور ندارد.

```mermaid
flowchart LR
    classDef client fill:#f1f5f9,stroke:#64748b,color:#0f172a
    classDef app fill:#ecfdf5,stroke:#059669,color:#0f172a
    classDef data fill:#fff7ed,stroke:#ea580c,color:#0f172a
    classDef ext fill:#faf5ff,stroke:#9333ea,color:#0f172a

    APPS["برنامه‌های گوشی"]
    subgraph LB["Load Balancer"]
        UI["صفحه و کاشی"]
        SVC["BalancerVpnService"]
        TUN["Tunnel (TUN)"]
        FWD["Forwarder<br/>TCP/UDP در فضای کاربر"]
        SCH["Scheduler"]
        PRB["Prober"]
        TRK["NetworkTracker"]
    end
    STORE[("usage.json<br/>SharedPreferences")]
    subgraph NET["شبکه‌ها"]
        WIFI["وای‌فای"]
        CELL["سیم‌کارت"]
        ETH["کابل شبکه"]
        BT["بلوتوث"]
    end
    INTERNET["اینترنت"]

    APPS -->|"بسته‌ی IP"| TUN
    UI -->|"شروع و توقف"| SVC
    SVC -->|"هر ثانیه"| SCH
    SVC --> PRB
    TUN --> FWD
    FWD -->|"کدام شبکه؟"| SCH
    TRK -->|"وصل و قطع شبکه"| SCH
    FWD -->|"socket چسبیده به شبکه"| WIFI & CELL & ETH & BT
    PRB -->|"TCP 443 / DNS"| WIFI & CELL & ETH & BT
    WIFI & CELL & ETH & BT --> INTERNET
    SVC --> STORE

    class APPS client
    class UI,SVC,TUN,FWD,SCH,PRB,TRK app
    class STORE data
    class WIFI,CELL,ETH,BT,INTERNET ext
    style FWD stroke:#1d4ed8,stroke-width:4px
```

**مسیر نمونه‌ی یک اتصال TCP:** برنامه‌ای SYN می‌فرستد → `Tunnel` آن را از TUN می‌خواند → `Forwarder.onPacket` یک `TcpSession` می‌سازد → `Scheduler.acquire` شبکه را برمی‌گزیند → `LinkBinder` سوکت واقعی را به همان شبکه می‌چسباند و وصل می‌شود → SYN-ACK به TUN نوشته می‌شود → دو thread داده را در دو جهت کپی می‌کنند → با FIN/RST، `Lease` آزاد می‌شود.

**چرا اتصال را خودمان تمام می‌کنیم:** سرور برای یک اتصال فقط یک فرستنده می‌پذیرد؛ بدون سرور واسط تنها راه استفاده از چند شبکه، باز کردن دوباره‌ی هر اتصال از یک شبکه است. بهایش این است که یک اتصال تکی سریع‌تر نمی‌شود.

## ۰-ب. پورت‌ها و نحوه‌ی بالا آمدن

برنامه روی هیچ پورتی گوش نمی‌دهد. فقط یک محیط دارد (گوشی).

| جزء | آدرس / مقصد | محل تنظیم |
|---|---|---|
| TUN | `10.111.222.2/32` | `BalancerVpnService.TUN_ADDRESS` |
| TUN (IPv6) | `fd00:6c62::2/128` | `BalancerVpnService.TUN_ADDRESS_IPV6` |
| DNS مجازی | `10.111.222.1:53` | `BalancerVpnService.VIRTUAL_DNS` |
| DNS عمومی | `1.1.1.1:53` · `8.8.8.8:53` | `BalancerVpnService.PUBLIC_DNS` |
| بررسی اینترنت | `1.1.1.1:443` · `8.8.8.8:443` | `HealthProbe.DEFAULT_TARGETS` |
| بررسی IPv6 | `[2606:4700:4700::1111]:443` · `[2001:4860:4860::8888]:443` | `HealthProbe.DEFAULT_IPV6_TARGETS` |

## ۰-ج. فایل‌های build/اجرا

| فایل | چه می‌کند | ورودی | خروجی | نکته |
|---|---|---|---|---|
| `install-android.bat` | `ANDROID_HOME` و `JAVA_HOME` و اتصال گوشی را بررسی می‌کند، `assembleRelease` می‌گیرد، APK را کپی و با `adb install -r` نصب و اجرا می‌کند | متغیرهای محیط؛ گوشی با USB debugging | `LoadBalancer.apk` در ریشه | `%SystemDrive%\tmpjava` را می‌سازد |
| `gradlew` / `gradlew.bat` | Gradle wrapper | نام task | `app/build/` | — |

خروجی نسخه‌دار release به‌صورت دستی در `Release/APK/` گذاشته می‌شود (در git نیست).

## ۹. Stack و نسخه‌ها

| پکیج | نسخه | نقش | محل |
|---|---|---|---|
| `com.android.application` (AGP) | 9.1.0 | build | `build.gradle.kts` |
| Gradle | 9.3.1 | build | `gradle/wrapper` |
| `junit:junit` | 4.13.2 | فقط تست | `app/build.gradle.kts` |

`applicationId = com.asra.loadbalancer` · `namespace = com.loadbalancer.app` · نسخه فقط در `app/build.gradle.kts`.

## ۱۰. ساختار پوشه‌ها

```
app/src/main/java/com/loadbalancer/app/
  engine/            منطق خالص JVM؛ هیچ import از android ندارد
    Link.kt          LinkKind, Health, LinkBinder, Link, Lease, Subnet
    Scheduler.kt     انتخاب شبکه و وزن‌ها
    HealthProbe.kt   HealthProbe, Prober
    AutoPauser.kt    تصمیم توقف/ادامه
    RateLimiter.kt   token bucket
    Forwarder.kt     ورود بسته‌ها، DnsRoute، رابط‌ها
    TcpSession.kt    TCP + SendBuffer
    UdpFlow.kt       UDP
    Packets.kt       خواندن و ساخت IPv4/IPv6، TCP، UDP، ICMPv6
    DomainMap.kt     IP ← نام سایت (DNS و SNI)
    UsageData.kt     مدل مصرف
  BalancerVpnService.kt   چرخه‌ی عمر و تیک یک‌ثانیه‌ای
  NetworkTracker.kt       requestNetwork برای هر نوع
  Tunnel.kt               خواندن TUN با poll
  MainActivity.kt, NetworkCard.kt, LiveChart.kt, UsageChart.kt, Ui.kt
  BalancerTileService.kt, BootReceiver.kt
  Settings.kt, UsageStore.kt, BalancerState.kt
app/src/test/java/…/engine/   تست‌های موتور
```

جهت وابستگی: کلاس‌های اندرویدی → `engine`. برعکسش ممنوع است تا موتور روی JVM تست شود.

## ۱۱. الگوها

### ۱۱.۱ مرز موتور و اندروید

هر چیز وابسته به پلتفرم با یک رابط کوچک به موتور داده می‌شود: `LinkBinder` (چسباندن socket)، `PacketSink` (نوشتن در TUN)، `UsageRecorder`، `OwnerResolver` (صاحب اتصال)، `Executor` و ساعت (`() -> Long`) برای تست. قاعده: کلاس تازه در `engine` زمان را از پارامتر بگیرد اگر تست رفتار زمانی لازم است.

### ۱۱.۲ انتخاب شبکه (`Scheduler.acquire`)

مقصد `null` یعنی «هر شبکه‌ای» (آدرس DNS مجازی VPN). بدون آن، چون این آدرس خصوصی است، هیچ پرسش DNS روی سیم‌کارت نمی‌رفت.

۱. مقصد روی subnet مستقیم یک شبکه‌ی غیر-سیم‌کارت ⇒ همان شبکه.
۲. مقصد خصوصی (10/8، 172.16/12، 192.168/16، 169.254/16) ⇒ سیم‌کارت کنار می‌رود اگر گزینه‌ی دیگری باشد.
۳. بهترین رتبه: `ONLINE` ← `CHECKING` ← `ONLINE` و پر از سقف ← `CHECKING` و پر ← `OFFLINE`.
۴. کم‌ترین `(flow فعال + ۱) / وزن`. flow‌ای که ۲ ثانیه داده نداشته فعال حساب نمی‌شود.
۵. اتصال‌های یک برنامه (`app:uid`) که هم‌زمان فعال‌اند پخش می‌شوند و اثر وزن حداکثر ۲ به ۱ است.

وزن = سرعت اندازه‌گیری‌شده نسبت به سریع‌ترین (کف 0.5). تا همه اندازه‌گیری نشده‌اند از تخمین پهنای باند اندروید استفاده می‌شود. شبکه‌ی دارای سقف سرعت می‌تواند تا 0.05 پایین بیاید.

### ۱۱.۲-الف IPv6

- آدرس‌ها همه‌جا `InetAddress` هستند و خانواده‌ی بسته‌ی پاسخ از روی آدرس تعیین می‌شود.
- اتصال IPv6 فقط به شبکه‌ای می‌رود که آدرس global IPv6 دارد (`Link.hasIpv6`). اگر نباشد TCP با RST و UDP با ICMPv6 port unreachable فوراً رد می‌شود تا برنامه به IPv4 برگردد.
- آدرس TUN از نوع unique local است تا اندروید برای سایت‌های دوگانه IPv4 را ترجیح دهد (RFC 6724)؛ این روش از net-merge گرفته شده و روی گوشی تأیید نشده.
- `ipv6OnlyIfEverywhere`: تا همه‌ی شبکه‌های سالم IPv6 نداشته باشند IPv6 رد می‌شود.
- اگر سیستم تنظیم IPv6 تونل را نپذیرد، TUN فقط با IPv4 ساخته می‌شود.
- از extension headerها فقط hop-by-hop، routing و destination options رد می‌شوند؛ fragment دور ریخته می‌شود.

**Files:** `engine/Packets.kt`، `engine/Scheduler.kt`، `engine/Forwarder.kt`، `BalancerVpnService.kt`

### ۱۱.۳ سلامت (`Prober`)

IPv4 و IPv6 جدا بررسی می‌شوند (`ipv4Health`، `ipv6Health`) و `health` بهترِ آن دو است.

`CHECKING` فوری، `ONLINE` هر ۱۵ ثانیه (و اصلاً نه وقتی داده می‌رسد)، `OFFLINE` هر ۴ ثانیه. بررسی: TCP به ۴۴۳، و اگر نشد پرسش DNS تصادفی از DNS خود شبکه (برای شبکه‌هایی که آدرس‌های عمومی را می‌بندند). شبکه‌ی پرترافیک با یک بررسی ناموفق `OFFLINE` نمی‌شود.

### ۱۱.۴ TCP (`TcpSession`)

- پنجره‌ی دریافت اعلامی = `256KB − داده‌ی ارسال‌نشده` (حداکثر 65535) تا آپلود سریع حافظه را پر نکند.
- داده‌ی تأییدنشده در `SendBuffer` 64KB می‌ماند و با سه ACK تکراری یا بعد از 300ms (دو برابر تا 5s) دوباره فرستاده می‌شود.
- اتصال بی‌پاسخ 60s و نیمه‌بسته 5 دقیقه بعد بسته می‌شود.
- window scaling و SACK اعلام نمی‌شود.

### ۱۱.۵ نمونه: افزودن نوع شبکه‌ی تازه

۱. مقدار تازه در `LinkKind`. ۲. نگاشت transport در `NetworkTracker.transport`. ۳. `label` و `color` در `Ui.kt` و رشته‌ی fa/en. کارت، نمودارها و مصرف خودکار آن را می‌شناسند.

**Files:** `engine/*.kt`، `NetworkTracker.kt`، `Ui.kt`

## ۱۲. قراردادهای API

برنامه API ندارد.

## ۱۳. امنیت

- برنامه خودش را از VPN بیرون می‌گذارد تا socket‌هایش حلقه نشوند.
- TLS باز نمی‌شود؛ فقط نام سایت از ClientHello (SNI) و پاسخ DNS خوانده می‌شود.
- مصرف و نام سایت‌ها فقط روی گوشی است و `allowBackup=false`.
- سرویس VPN `exported=false` و با `BIND_VPN_SERVICE`؛ کاشی با `BIND_QUICK_SETTINGS_TILE`.
- مجوزها: `INTERNET`، `ACCESS_NETWORK_STATE`، `CHANGE_NETWORK_STATE`، `FOREGROUND_SERVICE(_SPECIAL_USE)`، `POST_NOTIFICATIONS`، `RECEIVE_BOOT_COMPLETED`.

## ۱۴. داده

`files/usage.json` (نوشتن اتمی با `AtomicFile`، هر ۳۰ ثانیه و هنگام توقف، ۳۵ روز، حداکثر ۳۰۰ سایت در روز):

```json
{"2026-12-25": {"n": {"WIFI": 1}, "h": {"WIFI": [0]}, "s": {"example.com": 1}}}
```

قالب نسخه‌ی 1.0 (`w`,`c`,`hw`,`hc`) هنوز خوانده می‌شود.

## ۱۵. Cross-cutting

- **thread‌ها:** یک `tun-reader`، یک تایمر 100ms برای ارسال دوباره، دو thread برای هر اتصال TCP و یکی برای هر flow UDP (سقف 1024 و 512)، تیک سرویس روی main.
- **باتری:** `Tunnel` با `Os.poll` منتظر می‌ماند؛ TUN غیرمسدود است و خواندن بدون poll یک هسته را می‌سوزاند.
- **زبان:** `values/strings.xml` (انگلیسی) و `values-fa`؛ هر کلید در هر دو.
- **لاگ:** ندارد.

## ۱۶. پیکربندی

| کلید SharedPreferences `settings` | پیش‌فرض | معنا |
|---|---|---|
| `speed_based` | true | تقسیم بر اساس سرعت |
| `network_dns` | false | DNS خود هر شبکه |
| `ipv6_everywhere` | false | IPv6 فقط وقتی همه‌ی شبکه‌ها دارند |
| `auto_pause` | false | توقف با یک شبکه |
| `start_on_boot` | false | اجرا با روشن‌شدن |
| `mobile_cap_mb` | 0 | سقف روزانه (0 = ندارد) |
| `enabled_<KIND>` | true | استفاده از شبکه |
| `limit_<KIND>` | 0 | سقف سرعت مگابیت |

سرویس تنظیمات را هر ثانیه می‌خواند، پس بدون راه‌اندازی دوباره اعمال می‌شوند.

## ۱۷. راه‌اندازی سرویس

۱. `showForeground` (باید ظرف ۵ ثانیه) → ۲. `Scheduler` و `Prober` → ۳. `NetworkTracker.start` → ۴. با اولین شبکه یا بعد از ۳ ثانیه `establish` (TUN، `Forwarder`، `Tunnel`) → ۵. تیک یک‌ثانیه‌ای: تنظیمات، وزن‌ها، بررسی سلامت، توقف خودکار، وضعیت، اعلان.

ترتیب ۳ پیش از ۴ لازم است: TUN بدون شبکه اولین اتصال همه‌ی برنامه‌ها را رد می‌کند.

## ۱۸. تست

JUnit 4 روی JVM، نام `<unit>_<scenario>_<expected>`؛ ۶۹ تست در `SchedulerTest`، `PolicyTest`، `ProtocolTest` و `ForwarderTest` (بسته‌ی خام TCP/UDP در برابر سرور محلی، شامل گم‌شدن بسته و آپلود کند).

```
gradlew testDebugUnitTest
```

## ۱۹. Build و استقرار

- `gradlew assembleRelease` با امضای `keystore.properties`.
- CI ندارد.
- ساخت به Google Maven نیاز دارد؛ از بعضی شبکه‌ها پاسخ `404` می‌دهد و ساخت بدون VPN یا کش آماده شکست می‌خورد.

## ۲۰. موجودیت‌های پایه

ندارد (مخصوص بک‌اند).

## ۲۱. تفاوت‌های عمدی

| تفاوت | دلیل | فایل |
|---|---|---|
| سورس در ریشه است، نه در `Android/` | ساختار موجود و اسکریپت نصب | — |
| فقط تم تیره | ظاهر قبلی برنامه | `Ui.kt` |
| فونت سیستم | بدون وابستگی و فایل اضافه | `Ui.kt` |
| stack دستی TCP به‌جای gVisor (روش net-merge) | Kotlin خالص، APK کوچک، بدون Go/NDK | `TcpSession.kt` |

## ۲۲. شکاف‌های شناخته‌شده

| شکاف | اثر | راه‌حل پیشنهادی |
|---|---|---|
| روی گوشی واقعی تست نشده | رفتار VpnService، چند شبکه، کاشی و boot تأیید نشده | تست دستی روی گوشی با وای‌فای + سیم‌کارت |
| IPv6 فقط روی loopback تست شده | ترجیح IPv4، تشخیص IPv6 شبکه و 464XLAT تأیید نشده | تست روی گوشی |
| ICMP و fragment رد می‌شوند | ping کار نمی‌کند | — |
| مصرف هنگام توقف خودکار شمرده نمی‌شود | آمار و سقف روزانه کمتر از واقع | خواندن `NetworkStatsManager` |
| کلاس‌های اندرویدی و خواندن/نوشتن `usage.json` تست ندارند | خطای آن‌ها دیر دیده می‌شود | تست instrumented |
| lint اجرا نشده | هشدارهای lint نامعلوم | `gradlew lintDebug` با دسترسی به Google Maven |

## ۲۳. تاریخچه

| تاریخ | تغییر | breaking؟ |
|---|---|---|
| 2026-12-25 | 1.1: عبور IPv6 از تونل؛ رفع نرفتن پرسش DNS روی سیم‌کارت | خیر |
| 2026-12-25 | 1.1: کابل شبکه و بلوتوث، بررسی سلامت، وزن سرعت، سقف‌ها، توقف خودکار، کاشی، boot؛ رفع busy loop خواندن TUN، نشت حافظه‌ی آپلود، ارسال دوباره، شمارنده‌ی اتصال | خیر (مصرف قدیمی خوانده می‌شود) |
