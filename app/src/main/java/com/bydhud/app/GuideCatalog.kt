package com.bydhud.app

internal data class GuideStep(
    val tab: RuntimeTab,
    val section: String?,
    val group: String,
    val target: String,
    val title: String,
    val explanation: String,
    val related: List<String> = emptyList()
) {
    val targets = listOf(target) + related
}

internal class GuideTour(val steps: List<GuideStep>, val index: Int = 0) {
    val current = steps[index]
    val singleTopic get() = steps.size == 1
    val first get() = index == 0
    val last get() = index == steps.lastIndex
    fun previous() = if (first) this else GuideTour(steps, index - 1)
    fun next() = if (last) null else GuideTour(steps, index + 1)
}

internal fun List<GuideStep>.matching(query: String): List<GuideStep> {
    val words = query.trim().split(Regex("\\s+"))
    return filter { step ->
        val text = "${step.group} ${step.title} ${step.explanation}"
        words.all { text.contains(it, ignoreCase = true) }
    }
}

internal fun guideCatalog(c: Copy): List<GuideStep> = buildList {
    fun t(uk: String, en: String, ru: String) = c.language.choose(uk, en, ru)
    var tab = RuntimeTab.Apps
    var category: String? = null
    var group = t("Верхня панель", "Top bar", "Верхняя панель")
    fun section(key: String, name: String) {
        tab = RuntimeTab.Options
        category = key
        group = name
    }
    fun step(target: String, title: String, body: String, vararg related: String) {
        add(GuideStep(tab, category, group, target, title, body, related.toList()))
    }
    step("status", t("Стан HUD та дозволів", "HUD and permissions", "Состояние HUD и разрешений"), t(
        "Перша позначка показує стан виводу навігації. Дві наступні показують доступ ADB і дозволи застосунку. Поки маршруту немає, HUD може очікувати.",
        "The first indicator shows navigation output. The next two show ADB access and app permissions. The HUD can be idle while there is no route.",
        "Первый индикатор показывает состояние вывода навигации. Два следующих показывают доступ ADB и разрешения приложения. Без маршрута HUD может ожидать."))
    step("mail", t("Пошта", "Mail", "Почта"), t(
        "Тут можна написати розробнику й отримати відповідь. Для підключення відкрийте налаштування пошти та надайте згоду. Червона крапка означає, що є непрочитані листи.",
        "Contact the developer and receive replies here. To connect, open Mail settings and give consent. A red dot means you have unread messages.",
        "Здесь можно написать разработчику и получить ответ. Для подключения откройте настройки почты и дайте согласие. Красная точка означает, что есть непрочитанные письма."))
    step("mail-list", t("Вхідні листи", "Inbox", "Входящие письма"), t(
        "Нові листи виділено кольором і жирним шрифтом. «Отримати» перевіряє пошту. Щоб змінити позначку прочитання, виберіть листи та натисніть відповідний конверт.",
        "Unread messages have a tinted background and bold text. Receive checks for new mail. Select messages and use the envelope buttons to mark them read or unread.",
        "Новые письма выделены цветом и жирным шрифтом. «Получить» проверяет почту. Чтобы изменить отметку прочтения, выберите письма и нажмите нужный конверт."),
        "mail-folders", "mail-receive", "mail-read")
    step("mail-profile", t("Налаштування пошти", "Mail settings", "Настройки почты"), t(
        "Натисніть шестерню в пошті. Для підключення вкажіть нік і надайте згоду. Опис авто необов’язковий. Якщо відкликати згоду, листи залишаться, а обмін зупиниться.",
        "Open the gear in Mail. Enter a nickname and give consent to connect. Vehicle details are optional. Withdrawing consent stops mail exchange and keeps your messages.",
        "Нажмите шестерёнку в почте. Для подключения укажите ник и дайте согласие. Описание авто необязательно. Если отозвать согласие, письма сохранятся, а обмен остановится."))
    step("mail-notifications", t("Оголошення та віджет пошти", "Announcements and mail pop-up", "Объявления и виджет почты"), t(
        "Загальні оголошення можна вимкнути окремо від особистих листів. Натискання на спливаючий віджет сховає його, а лист залишиться непрочитаним.",
        "You can turn off announcements and still receive personal mail. Tap the pop-up to dismiss it without marking the message as read.",
        "Общие объявления можно отключить отдельно от личных писем. Нажатие на всплывающий виджет скроет его, а письмо останется непрочитанным."))
    step("support", t("Проєкт і підтримка", "Project and support", "Проект и поддержка"), t(
        "Тут є посилання на відкритий код BYD HUD і способи добровільно підтримати проєкт. Застосунок безкоштовний.",
        "Find the BYD HUD source code and optional ways to support the project here. The app is free.",
        "Здесь есть ссылка на открытый код BYD HUD и способы добровольно поддержать проект. Приложение бесплатное."))

    group = c.apps
    step("versions", t("Версії навігаторів", "Navigator versions", "Версии навигаторов"), t(
        "Тут можна завантажити сумісні версії Waze і Google Maps. Оновлення BYD HUD не оновлює навігатори автоматично.",
        "Download compatible versions of Waze and Google Maps here. Updating BYD HUD does not update the navigators automatically.",
        "Здесь можно загрузить совместимые версии Waze и Google Maps. Обновление BYD HUD не обновляет навигаторы автоматически."))
    step("toggle-app.revanced.android.apps.maps", t("Навігатор для HUD", "Navigator for the HUD", "Навигатор для HUD"), t(
        "Увімкніть HUD у рядку потрібного навігатора, а потім прокладіть у ньому маршрут. У прикладі вибрано Google Maps.",
        "Turn on HUD for the navigator you want to use, then start a route in it. This example uses Google Maps.",
        "Включите HUD в строке нужного навигатора, затем проложите в нём маршрут. В примере выбран Google Maps."))
    step("transfer-app.revanced.android.apps.maps", c.sendDashboard, t(
        "Спочатку запустіть застосунок. Ця кнопка переносить його вікно з планшета на приборку й повертає назад. Вивід підказок на лобове скло налаштовується окремо.",
        "Start the app first. This button moves its window between the tablet and the instrument cluster. Windshield guidance has its own switch.",
        "Сначала запустите приложение. Эта кнопка переносит его окно с планшета на приборную панель и обратно. Вывод подсказок на лобовое стекло настраивается отдельно."))

    section("runtime-permissions", c.permissionsRuntime)
    step("adb-permissions", c.adbPermissions, t(
        "Надайте доступ і підтвердьте запит у системному вікні. Щоб авто запам’ятало ключ ADB, встановіть прапорець «Завжди дозволяти».",
        "Grant access and confirm the system prompt. Select “Always allow” so the car remembers the ADB key.",
        "Предоставьте доступ и подтвердите запрос в системном окне. Чтобы автомобиль запомнил ключ ADB, установите флажок «Всегда разрешать»."))
    step("background-apps", t("Фонова робота й автозапуск", "Background use and auto-start", "Фоновая работа и автозапуск"), t(
        "Дозвольте BYD HUD працювати після згортання в системних налаштуваннях. Автозапуск вмикає службу після запуску системи.",
        "Allow BYD HUD to keep running in the system background settings. Auto-start launches the service when the system starts.",
        "В системных настройках разрешите BYD HUD работать после сворачивания. Автозапуск включает службу после запуска системы."), "boot-runtime")
    step("diagnostic-artifacts", c.saveScreenshotsLogs, c.saveScreenshotsLogsHint)
    step("check-for-updates", t("Оновлення та віджет-підказка", "Updates and notification widget", "Обновления и виджет-подсказка"), t(
        "Перевіряйте оновлення вручну або автоматично. Віджет сповістить про нову версію поверх інших застосунків. Окремо можна увімкнути бета-версії.",
        "Check for updates manually or automatically. The widget announces new versions over other apps. You can also opt in to beta releases.",
        "Проверяйте обновления вручную или автоматически. Виджет сообщит о новой версии поверх других приложений. Отдельно можно включить бета-версии."),
        "update-hint-widget", "beta-testing")
    step("shutdown", c.shutdown, c.shutdownHint)

    section("basic-navigation", c.basicNavigationOutput)
    step("png-output", t("Стрілки маневрів", "Maneuver arrows", "Стрелки манёвров"), t(
        "PNG показує маневр як картинку. Штатну динамічну стрілку малює автомобіль. Увімкніть потрібні варіанти з урахуванням можливостей HUD.",
        "PNG shows the maneuver as an image. The vehicle draws the native dynamic arrow. Enable the options your HUD supports.",
        "PNG показывает манёвр как картинку. Штатную динамическую стрелку рисует автомобиль. Включите нужные варианты с учётом возможностей HUD."), "native-output")
    step("maneuver-profile", t("Профіль маневрів", "Maneuver profile", "Профиль манёвров"), t(
        "Якщо напрямок стрілки відрізняється від підказки навігатора, перевірте профіль сумісності. Порівняти повороти можна у «Перевірці HUD».",
        "If the arrow points the wrong way, check the compatibility profile. Compare turns in HUD check.",
        "Если направление стрелки отличается от подсказки навигатора, проверьте профиль совместимости. Сравнить повороты можно в «Проверке HUD»."))
    step("lane-output", c.laneOutput, c.laneHint)
    step("street-output", t("Назва вулиці та транслітерація", "Street name and transliteration", "Название улицы и транслитерация"),
        c.streetHint + " " + c.textTransliterationHint, "text-transliteration")
    step("distance-output", c.distanceOutput, c.distanceHint + " " + c.smallDistanceHint, "small-distance-clamp")
    step("vehicle-position", t("Позиція авто та маршрут", "Vehicle position and route", "Положение авто и маршрут"), t(
        "Дозволяє враховувати розташування автомобіля та форму маршруту під час показу маневрів. Ефект залежить від підтримки автомобіля.",
        "Use the vehicle position and the shape of the route to display maneuvers. The effect depends on vehicle support.",
        "Учитывает положение автомобиля и форму маршрута при показе манёвров. Эффект зависит от поддержки автомобиля."))

    section("alerts", t("Попередження", "Alerts", "Предупреждения"))
    step("waze-alerts", c.showWazeAlerts, t(
        "Увімкніть попередження та виберіть поле для них на HUD. Для окремого поля можна вказати колір дистанції.",
        "Turn on alerts and choose where they appear on the HUD. In the separate field you can also choose the distance color.",
        "Включите предупреждения и выберите поле для них на HUD. Для отдельного поля можно задать цвет расстояния."),
        "waze-alert-field", "waze-warning-distance-color")

    section("route-eta", t("ЕТА маршруту", "Route ETA", "ETA маршрута"))
    step("eta-output-mode", t("Режим виводу ETA", "ETA output mode", "Режим вывода ETA"), t(
        "Штатний режим використовує поля автомобіля. Альтернативний дозволяє показати час прибуття, тривалість і відстань у полі вулиці або в експериментальному полі.",
        "Native mode uses the vehicle’s own fields. Alternative mode can show arrival time, travel time and distance in the street field or the experimental field.",
        "Штатный режим использует поля автомобиля. Альтернативный позволяет показать время прибытия, длительность и расстояние в поле улицы или в экспериментальном поле."))
    step("route-metrics-mode", t("До зупинки чи до кінця маршруту", "Next stop or final destination", "До остановки или до конца маршрута"), t(
        "За наявності проміжних зупинок виберіть, до якої точки показувати час та відстань. Потрібні дані має передати навігатор.",
        "For a route with stops, choose the destination used for time and distance. The navigator must supply these details.",
        "При наличии промежуточных остановок выберите, до какой точки показывать время и расстояние. Данные должен передать навигатор."), "eta-output-mode")
    step("eta-street-format", t("ETA у полі вулиці", "ETA in the street field", "ETA в поле улицы"), t(
        "Додайте показники перед назвою вулиці або замініть її повністю. Нижче можна вибрати, які з трьох показників залишити.",
        "Add the values before the street name or replace it entirely. Below, choose which of the three values to keep.",
        "Добавьте показатели перед названием улицы или замените его полностью. Ниже можно выбрать, какие из трёх показателей оставить."),
        "eta-output-field", "eta-wait-full-text")
    step("eta-output", t("Показники ETA", "ETA values", "Показатели ETA"), t(
        "Окремо вмикайте час прибуття, тривалість поїздки та залишок відстані. Для експериментального поля можна змінити колір кожного показника.",
        "Choose arrival time, remaining travel time and distance independently. In the experimental field, each value can have its own color.",
        "По отдельности включайте время прибытия, длительность поездки и оставшееся расстояние. В экспериментальном поле можно изменить цвет каждого показателя."),
        "remaining-time-output", "remaining-distance-output")

    section("maneuver-traffic-light", t("Поле світлофора", "Traffic-light field", "Поле светофора"))
    step("cruise-traffic-light-mode", t("Камери Waze без маршруту", "Waze cameras without a route", "Камеры Waze без маршрута"), t(
        "Поле світлофора може показувати відстань або час до камери. Виберіть кольори й пороги їх зміни.",
        "The traffic-light field can show distance or time to a camera. Choose colors and when they change.",
        "Поле светофора может показывать расстояние или время до камеры. Выберите цвета и пороги их смены."),
        "cruise-traffic-light-colors")
    step("maneuver-traffic-light-mode", t("Наступний маневр", "Next maneuver", "Следующий манёвр"), t(
        "Під час навігації тут можна показувати відстань або час до маневру. Значення понад 255 приховуються.",
        "During guidance this field can show distance or time to the next maneuver. Values above 255 are hidden.",
        "Во время навигации здесь можно показывать расстояние или время до манёвра. Значения выше 255 скрываются."),
        "maneuver-traffic-light-colors")

    section("speed-limit", t("Обмеження швидкості", "Speed limit", "Ограничение скорости"))
    step("speed-limit-mode", group, t(
        "Виберіть, де показувати ліміт навігатора. Штатні режими використовують поля авто, інші розміщують знак поруч із підказками навігації.",
        "Choose where to show the navigator’s speed limit. Native modes use vehicle fields. Other modes place the sign alongside navigation guidance.",
        "Выберите, где показывать лимит навигатора. Штатные режимы используют поля автомобиля, остальные размещают знак рядом с подсказками навигации."))
    step("speed-limit-native-fallback-mode", t("Запасний режим ADAS", "ADAS fallback", "Запасной режим ADAS"), t(
        "Якщо штатний знак ADAS не оновився, ліміт можна показати в іншому полі. Цей вибір доступний у режимі «Штатний/ADAS».",
        "If the native ADAS sign does not update, show the limit in another field. This choice is available in Native/ADAS mode.",
        "Если штатный знак ADAS не обновился, лимит можно показать в другом поле. Этот выбор доступен в режиме «Штатный/ADAS»."), "speed-limit-mode")

    section("map-display", t("Показ мапи", "Map display", "Показ карты"))
    step("map-output-mode", group, t(
        "Штатний режим передає мапу у відведене для неї поле. В експериментальному можна налаштувати розташування мапи та смуг. Підтримка залежить від авто.",
        "Native mode uses the vehicle’s map area. Experimental mode lets you arrange the map and lanes. Support varies by vehicle.",
        "Штатный режим передаёт карту в отведённое для неё поле. В экспериментальном можно настроить расположение карты и полос. Поддержка зависит от автомобиля."))
    step("map-update-rate", t("Частота оновлення мапи", "Map refresh rate", "Частота обновления карты"), t(
        "Частіші оновлення дають плавніший рух мапи. Якщо планшет працює повільно, спробуйте нижчу частоту.",
        "More frequent updates make map movement smoother. If your tablet slows down, try a lower rate.",
        "Частые обновления делают движение карты плавнее. Если планшет работает медленно, попробуйте меньшую частоту."), "map-output-mode")
    step("map-source-profiles", t("Профілі мапи", "Map profiles", "Профили карты"), t(
        "Налаштуйте масштаб і зміщення мапи для кожного навігатора окремо. Перевіряйте розміщення на HUD, коли авто стоїть.",
        "Adjust the map scale and position separately for each navigator. Check the result on the HUD while parked.",
        "Настройте масштаб и смещение карты для каждого навигатора отдельно. Проверяйте расположение на HUD на стоянке."))
    step("map-layout-preset", t("Мапа та смуги", "Map and lanes", "Карта и полосы"), t(
        "Виберіть розташування мапи й смуг. Положення та розміри можна уточнити повзунками нижче.",
        "Choose a layout for the map and lanes. Fine-tune their position and size with the sliders below.",
        "Выберите расположение карты и полос. Положение и размеры можно уточнить ползунками ниже."), "map-layout-defaults")
    step("map-layout-map-x", t("Положення й масштаб мапи", "Map position and scale", "Положение и масштаб карты"), t(
        "Вирівняйте мапу по горизонталі й вертикалі. Потім підберіть масштаб, за якого добре видно маршрут.",
        "Adjust the map horizontally and vertically, then set a scale that keeps the route visible.",
        "Выровняйте карту по горизонтали и вертикали. Затем подберите масштаб, при котором хорошо виден маршрут."),
        "map-layout-map-y", "map-layout-map-scale")
    step("map-layout-lane-x", t("Положення й масштаб смуг", "Lane position and scale", "Положение и масштаб полос"), t(
        "Змістіть смуги та підберіть їх розмір, щоб вони не перекривали мапу.",
        "Move and resize the lane arrows so they leave the map visible.",
        "Сместите полосы и подберите их размер, чтобы они не перекрывали карту."),
        "map-layout-lane-y", "map-layout-lane-scale")

    section("waze-features", c.wazeFeatures)
    step("waze-custom-surface", c.customSurface, c.customSurfaceHint)
    section("extra-navigation", c.extraNavigationOptions)
    step("tbt-without-hud", t("Картка навігації TBT", "TBT navigation card", "Карточка навигации TBT"), t(
        "Картку з підказками на приборці можна створювати навіть без виводу на HUD. Друга опція відкриває її автоматично на початку виводу на HUD.",
        "Create a guidance card on the cluster even without HUD output. The second switch opens the card automatically when HUD output starts.",
        "Карточку подсказок на приборной панели можно создавать даже без вывода на HUD. Вторая опция открывает её автоматически в начале вывода на HUD."), "switch-to-tbt-on-hud-start")
    step("text-direction", c.textDirectionOutput, c.textDirectionOutputHint)
    section("dashboard-window-profile", c.dashboardWindowSize)
    step("dashboard-screen-mode", c.dashboardScreenMode, t(
        "Виберіть часткове або повноекранне вікно на приборці. Кожен режим має свої розміри та масштаб.",
        "Choose a partial or full-screen window on the instrument cluster. Each mode has its own dimensions and scale.",
        "Выберите частичное или полноэкранное окно на приборной панели. Для каждого режима задаются свои размеры и масштаб."))
    step("dashboard-keep-black-background", t("Чорне тло", "Black background", "Чёрный фон"), t(
        "Залиште чорне тло на приборці після повернення навігатора на планшет, якщо так зручніше читати штатні показники.",
        "Keep the cluster background black when the navigator returns to the tablet if that makes vehicle information easier to read.",
        "Оставьте чёрный фон на приборной панели после возврата навигатора на планшет, если так удобнее читать штатные показатели."))
    step("dashboard-width", t("Розміри вікна", "Window size", "Размеры окна"), t(
        "Задайте ширину і висоту вікна у відсотках від розміру приборки. Залиште місце для штатних показників.",
        "Set the width and height as percentages of the cluster display. Leave room for the vehicle’s own indicators.",
        "Задайте ширину и высоту окна в процентах от размера приборной панели. Оставьте место для штатных показателей."), "dashboard-height")
    step("dashboard-offset", t("Положення та масштаб", "Position and scale", "Положение и масштаб"),
        c.dashboardOffsetHint + " " + c.dashboardScaleHint, "dashboard-scale")
    section("dashboard-widget", t("Віджет приборки", "Dashboard widget", "Виджет приборки"))
    step("widget-shape", group, t(
        "Виберіть форму плаваючої кнопки. Вона дає швидкий доступ до режимів приборки поверх інших застосунків. Праворуч показано приклад.",
        "Choose a shape for the floating button. It provides quick access to cluster modes over other apps. The preview is on the right.",
        "Выберите форму плавающей кнопки. Она даёт быстрый доступ к режимам приборной панели поверх других приложений. Справа показан пример."), "widget-sample")
    step("widget-auto-collapse", t("Автозгортання віджета", "Auto-collapse widget", "Автосворачивание виджета"), t(
        "Виберіть, коли згортати віджет після дії або бездіяльності.",
        "Choose when the widget collapses after an action or a period of inactivity.",
        "Выберите, когда сворачивать виджет после действия или бездействия."), "widget-auto-collapse-inactivity")
    step("widget-size", t("Вигляд віджета", "Widget appearance", "Вид виджета"), t(
        "Налаштуйте розмір, розгортання, прозорість і кольори. Приклад праворуч допомагає оцінити вигляд кнопки.",
        "Adjust size, expansion direction, opacity and colors. Use the preview on the right to see the resulting button.",
        "Настройте размер, направление раскрытия, прозрачность и цвета. Пример справа показывает вид кнопки."),
        "widget-opening-direction", "widget-corner-radius", "widget-sample")
    section("dashboard-move", t("Перенесення на приборку", "Dashboard transfer", "Перенос на приборную панель"))
    step("move-create-profile", t("Кнопки керма", "Steering wheel buttons", "Кнопки руля"), t(
        "Створіть профіль для кнопки керма, виберіть тип натискання, застосунок і дію. Врахуйте, що кнопка може вже мати штатне призначення.",
        "Create a steering wheel button profile, then choose the gesture, app and action. The button may already have a vehicle function.",
        "Создайте профиль кнопки руля, выберите тип нажатия, приложение и действие. У кнопки уже может быть штатное назначение."))

    category = null
    tab = RuntimeTab.Storage
    group = c.storage
    step("log-limit", c.navLogsFolderLimit, c.navLogsFolderLimitHint)
    step("log-days", c.shareSelected, t(
        "Позначте дні з потрібною поїздкою та виберіть спосіб передачі архіву. Логи можуть містити координати й назви вулиць. Тут показані лише приклади.",
        "Select the days of your trip and choose how to share the archive. Logs may contain coordinates and street names. These entries are examples.",
        "Отметьте дни с нужной поездкой и выберите способ передачи архива. Логи могут содержать координаты и названия улиц. Здесь показаны только примеры."), "example-day")
    step("log-actions", t("Logcat та конфігурація", "Logcat and configuration", "Logcat и конфигурация"), t(
        "Logcat записує системні події. Експорт конфігурації збирає відомості про авто та застосунки. Передавайте архів лише довіреному отримувачу.",
        "Logcat records system events. Configuration export collects vehicle and app information. Only share the archive with a trusted recipient.",
        "Logcat записывает системные события. Экспорт конфигурации собирает сведения об автомобиле и приложениях. Передавайте архив только доверенному получателю."), "configuration")
    tab = RuntimeTab.Patch
    group = c.patch
    step("patch-com.waze", c.availableNavigators, t(
        "Перевірте встановлений навігатор або виберіть його файл. Перевірка покаже доступні зміни. Перед заміною застосунку збережіть важливі дані.",
        "Check the installed navigator or select its file. The check shows available changes. Back up important data before replacing an app.",
        "Проверьте установленный навигатор или выберите его файл. Проверка покажет доступные изменения. Перед заменой приложения сохраните важные данные."))
    tab = RuntimeTab.HudCheck
    group = c.hudCheck
    step("basic", c.basicOutput, t(
        "На стоянці можна перевірити маневри, смуги, відстань і назву вулиці без активного маршруту. У гіді перевірка не запускається.",
        "While parked, check maneuvers, lanes, distance and street names without a route. The guide does not start the test.",
        "На стоянке можно проверить манёвры, полосы, расстояние и название улицы без маршрута. Гид не запускает проверку."))
    step("extended", c.extendedOutput, t(
        "Порівняйте додаткові поля HUD. Автоматичний цикл перебирає приклади, а ручний режим дозволяє роздивитися один крок.",
        "Compare additional HUD fields. The automatic cycle moves through samples. Manual mode lets you inspect one step.",
        "Сравните дополнительные поля HUD. Автоматический цикл перебирает примеры, а ручной режим позволяет рассмотреть один шаг."))
    step("shanghai", t("Тест у Шанхаї", "Shanghai test", "Тест в Шанхае"), t(
        "На стоянці можна перевірити штатну китайську навігацію на змодельованому маршруті. Тест тимчасово підміняє координати й записує Logcat.",
        "While parked, try the built-in Chinese navigation on a simulated route. The test temporarily replaces GPS coordinates and records Logcat.",
        "На стоянке можно проверить штатную китайскую навигацию на смоделированном маршруте. Тест временно подменяет координаты и записывает Logcat."))
}
