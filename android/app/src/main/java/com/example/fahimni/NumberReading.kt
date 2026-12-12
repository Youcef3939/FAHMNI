package com.example.fahimni

// ---------------------------------------------------------------------------------------------
// "Read my numbers": the digits hidden on the photo, said by the phone itself. Plain Kotlin,
// unit-tested. This file is given a voice and nothing else: no digit can leave the phone from here.
// Nothing here is ever logged.
// ---------------------------------------------------------------------------------------------

/** A voice of the phone that works without a connection. False: there is none, nothing was said. */
fun interface OnDeviceVoice {
    fun speak(text: String, onDone: () -> Unit): Boolean
}

/** Each value with its label, digit by digit: "CIN. 1 2 3 4 5 6 7 8". */
fun spokenNumbers(findings: List<Finding>, label: (SensitiveLabel) -> String): String =
    findings.joinToString(". ") { finding ->
        val digits = finding.value.filterNot { it.isWhitespace() || it == '-' || it == '–' }
        "${label(finding.label)}. ${digits.toList().joinToString(" ")}"
    }

/** Says the numbers with [voice] only, then calls [onDone]. False if the phone has no such voice. */
fun readNumbersAloud(
    findings: List<Finding>, label: (SensitiveLabel) -> String, voice: OnDeviceVoice, onDone: () -> Unit,
): Boolean = voice.speak(spokenNumbers(findings, label), onDone)
