# AdGuard Split Proxy

LSPosed-модуль и приложение-компаньон для **AdGuard for Android**, разделяющее маршрутизацию исходящего прокси в зависимости от типа сети.

## Возможности

- **Раздельные списки по типу сети:**
  - **Wi-Fi / Ethernet (белый список):** через исходящий прокси AdGuard идут только отмеченные приложения, остальной трафик — напрямую.
  - **Мобильная сеть (чёрный список):** через прокси идёт весь трафик, кроме отмеченных исключений.
- **Карантин новых приложений:** новые установки (не обновления) автоматически добавляются в чёрный список мобильной сети (не VPN на обеих сетях), а в шторке появляется уведомление с быстрыми кнопками выбора (`VPN: только мобильная` / `VPN: везде`). При удалении приложения записи о нём автоматически очищаются.
- **Автопереключение прокси в AdGuard:** автоматическая смена активного исходящего прокси AdGuard при переходе между Wi-Fi и мобильной сетью. Доступен выбор из живого списка прокси, настроенных в AdGuard, и проверка корректности переключения.
- **Управление прокси AdGuard:** переключатель главного исходящего прокси AdGuard прямо из интерфейса модуля с отображением реального состояния.
- **Режимы маршрутизации:** `Авто` (по спискам), `Wi-Fi → VPN` (весь Wi-Fi через прокси), `Моб. → прямо` (вся мобильная сеть напрямую).
- **Служебные процессы (`uid ≤ 0`):** отдельное управление маршрутизацией для сокетов ядра и `root` без имени пакета (для Wi-Fi и мобильной сети независимо).
- **Учёт исключений AdGuard:** отображение пометки для приложений, у которых в самом AdGuard отключено направление трафика через TUN, и отдельный фильтр для таких приложений.
- **Поиск и фильтрация:** сортировка по принципу «Установленные» (включая предустановленные приложения с иконкой) и скрытые «Системные» процессы; поиск по всем приложениям с подсветкой и подсчётом совпадений по категориям.
- **Подробное логирование на диск:** отключаемая запись логов маршрутизации с ротацией каждые 12 часов, автоматическим удалением файлов старше 7 дней и кнопкой отправки лога.
- **Резервное копирование и автоматизация:** экспорт и импорт списков и настроек в JSON со строгой проверкой формата; поддержка управления из Tasker / MacroDroid через Intent.

---

## VoWiFi и обход TUN AdGuard (переключатель + root-скрипт)

**Проблема.** Когда AdGuard держит `tun0`, пересогласование IPsec-SA для VoWiFi (ePDG) ломается и не поднимается до перезагрузки или режима полёта. В правилах Android UID `0–999` по умолчанию идут в `tun0` (`uidrange 0-999 lookup tun0`), а часть пакетов телефонии может оставаться внутри `tun0`.

**Как работает единый переключатель** (**Настройки → «Обход TUN AdGuard (ядро / VoWiFi)»**):

| Режим | Хук в AdGuard (при перезапуске VPN) | Root-скрипт `scripts/vowifi-tun-bypass/` (автоматически, ≤ 5 с) |
| --- | --- | --- |
| **Выключено** | Не трогает `tun0` | Снимает все правила (`ip rule pref 12500` и `mangle/VOWIFI_BYPASS`) |
| **Телефония** *(по умолчанию)* | Исключает из `tun0` пакеты телефонии/IMS/IWLAN (`addDisallowedApplication` по префиксам) | Через `iptables`/`ip6tables` (`mangle OUTPUT`) помечает только IKE/ESP (`UDP 500/4500`, `ESP`) от UID `0–999` меткой `0x20000` (`protectedFromVpn`, мимо `tun0`) |
| **Вся система** | То же самое | Через `ip rule pref 12500` направляет в таблицу реальной сети **весь** трафик UID `0–999` без фильтра по портам |

Переключатель **напрямую** управляет скриптом: демон каждые 5 с читает `tunBypassMode` из `split_proxy_prefs.xml` (поддерживается путь LSPosed `/data/misc/*/prefs/ru.evilraider.adguardsplit/` и стандартный `/data/user/0/...`).

### Установка скрипта без клонирования репозитория (одним куском, Windows `cmd`)

```bat
curl -fsSL https://raw.githubusercontent.com/evil-raider/AdGuardSplitProxy/main/scripts/vowifi-tun-bypass/vowifi_tun_bypass.sh -o vowifi_tun_bypass.sh && curl -fsSL https://raw.githubusercontent.com/evil-raider/AdGuardSplitProxy/main/scripts/vowifi-tun-bypass/install.sh -o vowifi_install.sh && adb push vowifi_tun_bypass.sh /sdcard/vowifi_tun_bypass.sh && adb push vowifi_install.sh /sdcard/vowifi_install.sh && adb shell "su -c 'sh /sdcard/vowifi_install.sh /sdcard/vowifi_tun_bypass.sh'" && del vowifi_tun_bypass.sh vowifi_install.sh
```

Скрипт ставится в `/data/adb/service.d/vowifi_tun_bypass.sh` (автозапуск при загрузке без блокировки старта системы, защита PID-файлом от дублей).

### Полезные команды

```bash
adb shell "su -c '/data/adb/service.d/vowifi_tun_bypass.sh status'"   # текущий режим, правила, таблицы, лог
adb shell "su -c '/data/adb/service.d/vowifi_tun_bypass.sh diag'"     # опциональный снимок -> /sdcard/vowifi_diag.txt
adb shell "su -c 'pkill -f vowifi_tun_bypass.sh; /data/adb/service.d/vowifi_tun_bypass.sh remove; rm -f /data/adb/service.d/vowifi_tun_bypass.sh /data/local/tmp/vowifi_tun_bypass.pid'"
```

Переменные окружения (необязательные): `VOWIFI_MODE=off|telephony|all_system` (переопределяет режим из приложения), `VOWIFI_UIDS=0-999`, `VOWIFI_INTERVAL=5`. Лог пишется в `/data/local/tmp/vowifi_tun_bypass.log` (авторотация 256 КБ).

## Модуль `mihomo_proxy` для KernelSU Next

Готовый архив модуля лежит в репозитории: [`ksu-module/mihomo-proxy-ksu-v1.0.7.zip`](ksu-module/mihomo-proxy-ksu-v1.0.7.zip) (внутри официальный статический бинарник `MetaCubeX/mihomo linux-arm64 v1.19.35` и панель `Zashboard v3.30.0`).

### Зачем отдельный root-модуль вместо GUI-клиентов (FlClash / FlClashX)

- **Android 15/16/17 и OEM-прошивки (включая Nothing OS)** при неактивном системном `VpnService` (когда слот VPN отдан AdGuard) агрессивно замораживают или выгружают фоновый `ProxyService` GUI-клиентов даже при снятых ограничениях батареи. Разработчики FlClash принципиально отказались делать watchdog/автоперезапуск и поддержку `x-hwid`.
- **Root-демон без `iptables`/`TPROXY`:** `mihomo` запускается напрямую от `root` как нативный Linux-процесс без Flutter-оболочки (~25–40 МБ RAM), не трогает `iptables`, при запуске поднимает лимит дескрипторов (`ulimit -n`), защищён от `lmkd` (`oom_score_adj = -500`), проверяет процессы строго по `/proc/<pid>/cmdline`, использует файловую блокировку и экспоненциальный backoff (2 → 60 с) при сбоях.

### Текущее состояние и архитектура

- **Два независимых локальных входа (`mixed` HTTP+SOCKS5):** `127.0.0.1:7891` (`adguard-wifi` → группа `WIFI_VPN`) и `127.0.0.1:7892` (`adguard-mobile` → группа `MOBILE_VPN`), привязанные через правила `IN-NAME`.
- **Автогруппы `BYPASS_BEST` и `MAIN_BEST`:** настраиваются по ключевым словам из WebUI (по умолчанию `обход LTE белы` с экранированием спецсимволов RE2). `BYPASS_BEST` (`url-test` с `filter`) собирает только ноды обхода белых списков, `MAIN_BEST` (`url-test` с `exclude-filter`) — все остальные ноды. Для обеих задано `empty-fallback: REJECT` (чтобы пустой фильтр не свалился молча в `DIRECT`), а у всех автогрупп стоит проверка `expected-status: 204`.
- **Логика правил (`rules`):**
  1. Все локальные и немаршрутизируемые подсети (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `127.0.0.0/8`, `100.64.0.0/10`, `169.254.0.0/16`, `224.0.0.0/4`, `255.255.255.255/32`, `::1/128`, `fc00::/7`, `fe80::/10`) идут в `DIRECT` с флагом `no-resolve` (без лишних DNS-запросов).
  2. Сразу за ними стоит `IN-NAME,adguard-mobile,MOBILE_VPN` — мобильный профиль намеренно игнорирует доменные `DIRECT`-правила (вся фильтрация приложений остаётся на стороне `AdGuardSplitProxy`), но не проксирует локалку.
  3. Доменные `DIRECT`-исключения из WebUI применяются только к трафику `adguard-wifi`, после чего остальное уходит в `WIFI_VPN`.
- **Раздельные настройки и сохранность при обновлении:** данные и конфиг живут в `/data/adb/mihomo-proxy/` (`settings.env`, `config.yaml`, `providers/`, `run/`) с приватными правами `0700`/`0600`. При перепрошивке настройки сохраняются, а UI и `config.yaml` обновляются чисто при перезагрузке в `service.sh`; поддерживается режим `CUSTOM_CONFIG='1'`.

### Включённые возможности и неочевидные параметры (и почему именно так)

- **Статический бинарник `linux-arm64` + системные сертификаты Android:** в официальной сборке `GOOS=android` TCP Keep-Alive жёстко отключён в коде ядра, поэтому используется официальный статический `mihomo-linux-arm64` с `SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts:/data/misc/keychain/certs-added` и `disable-keep-alive: false`.
- **Обход TUN AdGuard без правки `iptables` (`routing-mark: 131072`):** метка `0x20000` (`protectedFromVpn` в Android `netd`) на всех исходящих и DNS-сокетах `mihomo` гарантирует выход трафика ядра напрямую через физический интерфейс (Wi-Fi/сотовая сеть) мимо `tun0` AdGuard без петли маршрутизации.
- **Полный отказ от IPv6 (`ipv6: false`, `dns.ipv6: false`, `override.ip-version: ipv4-prefer`):** исключает зависания на узлах без IPv6, двойные A+AAAA запросы и утечки мимо IPv4-туннеля, не затрагивая системный `ims` (VoLTE).
- **Keep-Alive (`disable-keep-alive: false`, `keep-alive-idle: 75`, `keep-alive-interval: 15`):** сокеты в простое проверяются раз в 75 с (не будят модем каждые 15 с в фоне, но укладываются в NAT-таймаут оператора), а при потере связи мёртвый сокет закрывается шагом в 15 с.
- **`tcp-concurrent: true` + `unified-delay: true`:** параллельный перебор IPv4-адресов до первого отклика и замер задержки нод в `AUTO_BEST`/`FALLBACK`/`BYPASS_BEST`/`MAIN_BEST` без учёта первого TLS-рукопожатия.
- **`sniffer` (`parse-pure-ip: true`, `force-dns-mapping: true`, `override-destination: false`, без `QUIC`):** восстанавливает домен по TLS SNI / HTTP Host даже когда AdGuard уже передал в SOCKS5 готовый IP (чтобы работали `DIRECT`-домены на Wi-Fi), но не подменяет IP назначения.
- **Устойчивый российский DNS-стек (`default-nameserver` / `proxy-server-nameserver` / `nameserver`):** 3 IPv4-резолвера (`77.88.8.8`, `195.208.4.1`, `62.76.76.62`) + кэш `cache-algorithm: arc`.
- **`ntp` (`ntp.ix.ru`, каждые `720` мин, `write-to-system: false`):** держит внутреннюю поправку времени для VLESS/REALITY раз в 12 часов, не вмешиваясь в системные часы Android.
- **Отключаемые логи на диск:** по умолчанию запись `mihomo.log` / `watchdog.log` отключена (`log-level: silent`, минимум износа флеш-памяти), при этом живой журнал в Zashboard работает всегда; при необходимости отладки запись на диск включается одним чекбоксом в WebUI (там же есть кнопка «Копировать»).
- **Универсальные подписки и автообновление:** `proxy-providers` нативно принимает как Clash YAML, так и V2Ray/INCY/base64-подписки, умеет передавать кастомные `User-Agent` и `x-hwid` и обновляет подписку каждые `3600` с.
- **Двойное управление без отдельного APK:** встроенный WebUI в KernelSU Next (`webroot/index.html` — старт/стоп/рестарт, статус PID и RAM, URL подписки, `User-Agent`, `x-hwid`, ключевые слова обхода, `DIRECT`-домены, лог-переключатель, проверка `mihomo -t`) + панель **Zashboard** (`http://127.0.0.1:9090/ui/`).

