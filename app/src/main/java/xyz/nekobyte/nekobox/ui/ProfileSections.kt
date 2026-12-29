package xyz.nekobyte.nekobox.ui

/** A leading flag names the exit, which can differ from the server address on the card. */
internal object ProfileSections {
    /** Members are indexes into the names. Countries and their exits keep first-appearance order. */
    class Section(val key: String, val title: String?, val members: List<Int>, val countries: Map<String, List<Int>> = emptyMap()) {
        val allFlags get() = countries.isNotEmpty()
    }

    // Older lists shared one key for Countries and Other.
    const val REST = ""

    // Trimmed profile names cannot collide with these keys.
    const val COUNTRIES = " countries"
    const val COUNTRY_PREFIX = " country:"
    const val OTHER = " other"
    private const val MIN_SIZE = 3

    // Some subscriptions use a flag as a badge for a numbered bypass pool.
    private val BYPASS = Regex("""^[^\p{L}\p{N}]*(?:bypass|обход|绕过|繞過)(?!\p{L})""", RegexOption.IGNORE_CASE)

    // Words that only lead a number ("№ 3", "# 3", "- 3"); a title does not end with them.
    private val NUMBER_MARKS = setOf("№", "#", "No.", "-", "–", "|", "·", ":")

    private val SPACE = Regex("\\s+")

    private fun leadingFlag(name: String) = ProfileWords.nameFlag(name.trimStart().take(4))

    private fun sharedStems(stems: List<String?>) = stems.filterNotNull().groupingBy { it }.eachCount().filter { (stem, count) -> stem.isNotEmpty() && count >= MIN_SIZE }.keys

    fun legacyFold(names: List<String>, sections: List<Section>): String? {
        val other = sections.firstOrNull { it.key == OTHER }
        val countries = sections.firstOrNull { it.allFlags }
        if (other == null) return countries?.key
        if (countries == null || other.members.any { leadingFlag(names[it]) == null }) return OTHER

        // Numbered exits had their own heading. If none belonged to the old remainder, only Bypass did.
        val stems = names.map(::stem)
        val shared = sharedStems(stems)
        return if (countries.members.any { stems[it] !in shared }) COUNTRIES else OTHER
    }

    /** The sections in the order their first profiles appear, or none when the names share nothing. */
    fun of(names: List<String>): List<Section> {
        val countries = linkedMapOf<String, MutableList<Int>>()
        val stems = names.mapIndexed { index, name ->
            val flag = leadingFlag(name)
            if (flag != null && !BYPASS.containsMatchIn(name.trimStart().drop(4))) {
                countries.getOrPut(flag) { mutableListOf() } += index
                null
            } else {
                stem(name)
            }
        }
        val nested = countries.values.any { it.size > 1 }
        val shared = sharedStems(stems)
        if (!nested && shared.isEmpty()) return emptyList()
        val members = linkedMapOf<String, MutableList<Int>>()
        stems.forEachIndexed { index, stem ->
            val key = when {
                stem == null -> REST
                stem in shared -> stem
                nested -> OTHER
                else -> REST
            }
            members.getOrPut(key) { mutableListOf() } += index
        }
        if (!nested && members.size < 2) return emptyList()
        return members.map { (key, indexes) ->
            when {
                key == REST && indexes.all { stems[it] == null } -> Section(COUNTRIES, null, indexes, countries)
                key == REST || key == OTHER -> Section(OTHER, null, indexes)
                else -> Section(key, title(indexes.map(names::get), key), indexes)
            }
        }
    }

    // A trailing number with the marks around it: "-2", " № 16 ★". Symbols alone stay part of a name.
    private val TRAILING_NUMBER = Regex("^(.*?)[^\\p{L}\\p{N}]*\\p{N}+[^\\p{L}\\p{N}]*$")

    /** The name without a trailing number and the symbols around it. */
    fun stem(name: String): String {
        val trimmed = name.trim()
        return TRAILING_NUMBER.find(trimmed)?.groupValues?.get(1) ?: trimmed
    }

    // The words all names begin with, without a trailing number mark; the stem when they share none.
    private fun title(names: List<String>, stem: String): String {
        var common = names.first().trim().split(SPACE)
        for (name in names.drop(1)) {
            common = common.zip(name.trim().split(SPACE)).takeWhile { (a, b) -> a == b }.map { it.first }
        }
        return common.dropLastWhile { it in NUMBER_MARKS }.joinToString(" ").ifEmpty { stem }
    }
}
