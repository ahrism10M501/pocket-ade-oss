package dev.pocketade

/** Keywords, numbers, strings and comments, in the order they are painted: a later rule wins where two overlap. */
private val CODE_RULES = listOf(
    Regex("\\b(class|fun|def|return|if|else|for|while|import|from|const|let|var|async|await|try|catch|except|val|override|private|public|interface|export|function|new|in|with|as|true|false|True|False|None|null)\\b") to 0xFFC8BAEB,
    Regex("\\b[0-9]+(?:\\.[0-9]+)?\\b") to 0xFFE2BF7B,
    Regex("\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'") to 0xFFB4DD86,
    Regex("(?m)(?://|#).*$") to 0xFF788775,
)

/** Color runs for the code editor as (characters, ARGB), not overlapping. Very large files stay plain so typing stays quick. */
fun codeColors(text: String): List<Pair<IntRange, Long>> {
    if (text.length > 120_000) return emptyList()
    val paint = LongArray(text.length)
    for ((regex, color) in CODE_RULES) regex.findAll(text).forEach { match -> for (i in match.range) paint[i] = color }
    val runs = mutableListOf<Pair<IntRange, Long>>()
    var start = 0
    for (i in 1..text.length) if (i == text.length || paint[i] != paint[start]) {
        if (paint[start] != 0L) runs += (start until i) to paint[start]
        start = i
    }
    return runs
}
