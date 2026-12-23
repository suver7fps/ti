package app.ti

/** A choice on the video screen: the chip text and the line under the chips that explains it. */
interface Option {
    val title: String
    val hint: String
}

enum class Transition(override val title: String, override val hint: String) : Option {
    CUT("Резко", "Кадр сменяется сразу. На большой скорости бодро, но перепады света и фона заметнее всего."),
    SHORT("Коротко", "Новый снимок быстро проявляется поверх старого."),
    FLOW("Перетекание", "Снимки перетекают без остановок. Лучше смотрится на 2–4 фото в секунду."),
    TRAIL("Шлейф", "Смешивает несколько соседних снимков. Случайные отличия гаснут, видны медленные перемены вроде бороды."),
    STRIPS("Полосы", "Слева прошлое, справа настоящее. Каждый новый снимок проходит по лицу волной."),
}

enum class Light(override val title: String, override val hint: String) : Option {
    RAW("Как снято", "Свет от снимка к снимку разный, поэтому ролик может мигать."),
    EVEN("Ровный", "Яркость и оттенок лица приведены к общему уровню. Сами фотографии не меняются."),
}

enum class Pace(override val title: String, override val hint: String) : Option {
    EVEN("Равномерно", "Каждому снимку поровну времени."),
    CALENDAR("По календарю", "Поровну времени каждому дню: пропуски видны как паузы."),
    EASE("Разгон", "Медленно в начале и в конце, быстро в середине."),
}

enum class Ending(override val title: String, override val hint: String) : Option {
    PAUSE("Пауза", "Последний снимок держится секунду."),
    SPLIT("Тогда и сейчас", "Половина лица с первого снимка, половина с последнего."),
    BOOMERANG("Бумеранг", "Быстро отматывает назад, и ролик закольцовывается."),
}

enum class Caption(override val title: String, override val hint: String) : Option {
    DATE("Дата", "Дата съёмки, как на снимках."),
    DAY("Номер дня", "Сутки начинаются в 5 утра, иначе ночной снимок попадает на следующий день."),
    NONE("Без подписи", "Чистый кадр."),
}

enum class Crop(override val title: String, override val hint: String) : Option {
    FULL("3:4", "Как снято, без обрезки."),
    TALL("9:16", "Вертикаль для сторис и Reels. Бока обрезаны, подпись поднята над кнопками."),
}

/** Everything the user can choose for the timelapse. [Timeline] turns it into frames. */
data class VideoStyle(
    val rate: Int = 8, // photos per second; days per second for Pace.CALENDAR
    val transition: Transition = Transition.SHORT,
    val light: Light = Light.RAW,
    val pace: Pace = Pace.EVEN,
    val ending: Ending = Ending.PAUSE,
    val caption: Caption = Caption.DATE,
    val crop: Crop = Crop.FULL,
) {
    /** For SharedPreferences and the debug hook, e.g. `8,SHORT,RAW,EVEN,PAUSE,DATE,FULL`. */
    fun encode() = listOf(rate, transition, light, pace, ending, caption, crop).joinToString(",")

    companion object {
        /** All of them divide 24 fps evenly, so every photo gets the same number of frames. */
        val RATES = listOf(1, 2, 3, 4, 6, 8, 12, 24)

        val PRESETS = listOf(
            "Классика" to VideoStyle(),
            "Плавно" to VideoStyle(3, Transition.FLOW, Light.EVEN, ending = Ending.SPLIT),
            "Быстро" to VideoStyle(12, Transition.CUT, Light.EVEN),
            "Шлейф" to VideoStyle(6, Transition.TRAIL, Light.EVEN),
            "Полосы" to VideoStyle(4, Transition.STRIPS, Light.EVEN, caption = Caption.NONE),
            "Сторис" to VideoStyle(6, Transition.SHORT, Light.EVEN, Pace.EASE, Ending.SPLIT, Caption.DAY, Crop.TALL),
        )

        /** The default style if [s] is absent or was written by an incompatible version. */
        fun decode(s: String?): VideoStyle = runCatching {
            val p = s!!.split(",")
            VideoStyle(
                p[0].toInt().also { require(it in RATES) }, Transition.valueOf(p[1]), Light.valueOf(p[2]),
                Pace.valueOf(p[3]), Ending.valueOf(p[4]), Caption.valueOf(p[5]), Crop.valueOf(p[6]),
            )
        }.getOrDefault(VideoStyle())
    }
}
