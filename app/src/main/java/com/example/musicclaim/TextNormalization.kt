package com.example.musicclaim

object TextNormalization {
    fun normalize(input: String): String = buildString(input.length) {
        input.forEach { char ->
            when (char) {
                in '０'..'９' -> append('0' + (char - '０'))
                '／' -> append('/')
                '（' -> append('(')
                '）' -> append(')')
                '【' -> append('[')
                '】' -> append(']')
                '　', ' ', '\n', '\r', '\t' -> Unit
                else -> append(char)
            }
        }
    }
}

object TaskProgressParser {
    private val progressRegex = Regex("([0-5])/5")

    fun parse(text: String): Int? {
        val normalized = TextNormalization.normalize(text)
        return progressRegex.findAll(normalized)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull()
    }
}
