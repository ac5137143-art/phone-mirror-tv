package dev.pmirror

/** Печать в телефон. ASCII — обычными кодами клавиш (работает везде), кириллица — вставкой через буфер обмена. */
object Typing {

    /** ЙЦУКЕН: латинская клавиша → русская буква/символ. */
    private val RU: Map<Char, Char> = mapOf(
        'q' to 'й', 'w' to 'ц', 'e' to 'у', 'r' to 'к', 't' to 'е', 'y' to 'н',
        'u' to 'г', 'i' to 'ш', 'o' to 'щ', 'p' to 'з', '[' to 'х', ']' to 'ъ',
        'a' to 'ф', 's' to 'ы', 'd' to 'в', 'f' to 'а', 'g' to 'п', 'h' to 'р',
        'j' to 'о', 'k' to 'л', 'l' to 'д', ';' to 'ж', '\'' to 'э',
        'z' to 'я', 'x' to 'ч', 'c' to 'с', 'v' to 'м', 'b' to 'и', 'n' to 'т',
        'm' to 'ь', ',' to 'б', '.' to 'ю', '`' to 'ё', '/' to '.', '@' to '"',
        '#' to '№', '$' to ';', '^' to ':', '&' to '?'
    )

    fun translate(ch: Char, ru: Boolean): Char {
        if (!ru) return ch
        val mapped = RU[ch.lowercaseChar()] ?: return ch
        return if (ch.isUpperCase()) mapped.uppercaseChar() else mapped
    }

    /** true — символ нельзя напечатать кодом клавиши, нужен INJECT_CLIPBOARD. */
    fun needsClipboard(ch: Char): Boolean = ch.code >= 128
}
