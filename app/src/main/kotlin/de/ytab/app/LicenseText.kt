package de.ytab.app

internal enum class LicensePart {
    Body,
    Heading,
    Item,
    Address,
}

internal data class LicenseParagraph(val text: String, val part: LicensePart = LicensePart.Body)

private val rule = Regex("""(?:-{4,}|={4,}|\*{4,})""")
private val itemStart = Regex("""^(?:\*|\(?[a-z]\))\s""")
private val section = Regex("""^\d+(?:\.\d+)?\. [A-Z][^.]{1,78}(?:\.(?=\s|$)|$)""")
private val field =
    Regex(
        """^(?:Copyright |GNU (?:Affero )?General Public License, version |Version \d|(?:Name|Description|Version|Author|Repository|License): )"""
    )

// C comment margins, Apache NOTICE boxes and MPL warranty frames are presentation only.
private fun String.contentLine(comment: Boolean): String =
    when {
        comment && (this == "/*" || this == "*/") -> ""
        comment -> removePrefix("*")
        startsWith("==") -> removeSurrounding("==")
        startsWith("* ") -> removeSurrounding("*")
        else -> this
    }.trim()

private fun String.isHeading(first: Boolean): Boolean =
    when {
        length > 80 -> false
        first && contains("License") -> true
        this == "Preamble" || startsWith("APPENDIX:") || startsWith("How to Apply ") -> true
        else -> any(Char::isLetter) && none(Char::isLowerCase)
    }

/** Reflow the fixed-width text for reading. Each asset stays intact in the APK. */
internal fun licenseParagraphs(source: String): List<LicenseParagraph> = buildList {
    val comment = source.trimStart().startsWith("/*")
    val lines = mutableListOf<String>()

    fun flush(heading: Boolean = false) {
        if (lines.isEmpty()) return
        val text = lines.joinToString(" ")
        // Apache places the numbered heading and the opening sentence on the same line.
        val title = section.find(text)?.value
        when {
            heading || lines.size == 1 && text.isHeading(isEmpty()) ->
                add(LicenseParagraph(text, LicensePart.Heading))
            title != null -> {
                add(LicenseParagraph(title, LicensePart.Heading))
                val body = text.drop(title.length).trimStart()
                if (body.isNotEmpty()) add(LicenseParagraph(body))
            }
            itemStart.containsMatchIn(text) -> add(LicenseParagraph(text, LicensePart.Item))
            else -> add(LicenseParagraph(text))
        }
        lines.clear()
    }

    for (raw in source.lineSequence()) {
        val line = raw.trim().contentLine(comment)
        when {
            line.isEmpty() -> flush()
            rule.matches(line) -> flush(heading = lines.size == 1)
            line.startsWith("http://") || line.startsWith("https://") -> {
                flush()
                add(LicenseParagraph(line, LicensePart.Address))
            }
            field.containsMatchIn(line) -> {
                flush(heading = lines.singleOrNull()?.none(Char::isWhitespace) == true)
                add(LicenseParagraph(line))
            }
            line.startsWith("Changes made by ") -> {
                flush()
                add(LicenseParagraph(line, LicensePart.Heading))
            }
            else -> {
                if (itemStart.containsMatchIn(line)) flush()
                lines += line
            }
        }
    }
    flush()
}
