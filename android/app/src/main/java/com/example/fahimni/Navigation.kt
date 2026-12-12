package com.example.fahimni

// ---------------------------------------------------------------------------------------------
// The one navigation map: buttons, the back button, the volume keys and the voice commands all
// ask [destination] where to go. Plain Kotlin, unit-tested.
//
// | Screen  | What it is              | Back (up)     | ورقة جديدة | أوراقي   | Volume up | Volume down | "ارجع"  | "ورقة أخرى" | "أوراقي"       |
// |---------|-------------------------|---------------|------------|----------|-----------|-------------|---------|-------------|----------------|
// | CAPTURE | the camera              | leaves (x2)   | (here)     | PAPERS   | PAPERS    | -           | -       | (here)      | PAPERS         |
// | ANSWER  | a new paper being read  | CAPTURE       | CAPTURE    | PAPERS   | repeat    | CAPTURE     | CAPTURE | CAPTURE     | PAPERS         |
// | PAPERS  | my papers, the list     | CAPTURE       | CAPTURE    | (here)   | repeat    | CAPTURE     | CAPTURE | CAPTURE     | reads the list |
// | DETAIL  | one saved paper         | PAPERS        | CAPTURE    | PAPERS   | repeat    | CAPTURE     | PAPERS  | CAPTURE     | PAPERS         |
// | PHOTO   | its photo, full screen  | DETAIL        | no bar     | no bar   | PAPERS    | CAPTURE     | DETAIL  | CAPTURE     | PAPERS         |
//
// On the camera the app only listens while a question is open (delete the waiting papers).
// While a yes/no question is open, volume up is yes and volume down is no, as before. The consent
// question has no bar. Leaving ANSWER with a paper that is not saved asks first ([leaving]).
// ---------------------------------------------------------------------------------------------

enum class Screen { CAPTURE, ANSWER, PAPERS, DETAIL, PHOTO }

/** One level up, or null: back on the camera leaves the app. */
fun Screen.up(): Screen? = when (this) {
    Screen.CAPTURE -> null
    Screen.ANSWER, Screen.PAPERS -> Screen.CAPTURE
    Screen.DETAIL -> Screen.PAPERS
    Screen.PHOTO -> Screen.DETAIL
}

val Screen.hasBottomBar: Boolean get() = this != Screen.PHOTO

/** The line said on entering the screen. None on ANSWER and on a fresh DETAIL: the answer is being read. */
val Screen.intro: Int?
    get() = when (this) {
        Screen.CAPTURE -> R.string.intro_capture
        Screen.ANSWER -> null
        Screen.PAPERS -> R.string.intro_papers
        Screen.DETAIL -> R.string.intro_detail
        Screen.PHOTO -> R.string.intro_photo
    }

/** Everything that can move between screens. */
enum class Control { BACK, NEW_PAPER_BUTTON, PAPERS_BUTTON, VOLUME_UP, VOLUME_DOWN, SAY_BACK, SAY_NEW_PAPER, SAY_PAPERS }

/** Where [control] leads from [screen]; null if it does not change the screen there. */
fun destination(screen: Screen, control: Control): Screen? {
    val to = when (control) {
        Control.BACK -> screen.up()
        Control.NEW_PAPER_BUTTON -> Screen.CAPTURE.takeIf { screen.hasBottomBar }
        Control.PAPERS_BUTTON -> Screen.PAPERS.takeIf { screen.hasBottomBar }
        Control.VOLUME_UP -> Screen.PAPERS.takeIf { screen == Screen.CAPTURE || screen == Screen.PHOTO }
        Control.VOLUME_DOWN -> Screen.CAPTURE
        Control.SAY_BACK -> screen.up()
        Control.SAY_NEW_PAPER -> Screen.CAPTURE
        Control.SAY_PAPERS -> Screen.PAPERS
    }
    return to.takeIf { it != screen }
}

/** The control a voice command stands for, or null if it does not navigate. */
fun voiceControl(intent: VoiceIntent): Control? = when (intent) {
    VoiceIntent.GO_BACK -> Control.SAY_BACK
    VoiceIntent.SCAN_ANOTHER -> Control.SAY_NEW_PAPER
    VoiceIntent.MY_PAPERS -> Control.SAY_PAPERS
    else -> null
}

/** What has to happen before the screen may change. */
enum class Leaving {
    GO,

    /** A paper that was not offered yet: "save it?" first. */
    ASK_TO_KEEP,

    /** Offline, nothing to keep as fields, but the photo would be lost: "keep the photo?" first. */
    ASK_TO_SAVE_PHOTO,

    /** One of those two questions is already open: ask it again, then go. */
    ASK_AGAIN,

    /** It is being saved (and the reminder offered): go when that is over. */
    AFTER_SAVING,
}

/**
 * Nothing of the current answer is lost without a word. [decided]: the user has already answered the save
 * question; [saved]: the paper is in "my papers"; [offlinePhoto]: an offline photo that only exists for now.
 */
fun leaving(
    screen: Screen, questionOpen: Boolean, saving: Boolean, decided: Boolean, canKeep: Boolean,
    saved: Boolean, offlinePhoto: Boolean,
): Leaving = when {
    questionOpen -> Leaving.ASK_AGAIN
    saving -> Leaving.AFTER_SAVING
    screen != Screen.ANSWER || decided || saved -> Leaving.GO
    canKeep -> Leaving.ASK_TO_KEEP
    offlinePhoto -> Leaving.ASK_TO_SAVE_PHOTO
    else -> Leaving.GO
}

/** On the camera, a second back within this time leaves the app. */
const val EXIT_WINDOW_MS = 2000L

fun exitsOnBack(lastBackAt: Long?, now: Long): Boolean = lastBackAt != null && now - lastBackAt <= EXIT_WINDOW_MS
