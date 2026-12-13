package com.amrrady.keystar

/**
 * One-shot lifetime for the copied-text suggestion chip.
 *
 * Amr's rule (Dec 13 2026): the chip may be offered once per copy. If he dismisses the
 * keyboard without using it, it must not come back the next time the keyboard is shown,
 * and copying again re-arms it.
 *
 * The state lives on the keyboard service, so it survives the input view being rebuilt
 * (theme change, layout re-render, a rotation) but not a new copy.
 *
 *   IDLE   nothing to offer
 *   ARMED  a copy happened and the chip has not been rendered yet
 *   SHOWN  the chip has been rendered in this keyboard session
 *
 * A copy that never got a chance to show (for example he copied while already typing,
 * when the chip is suppressed) stays ARMED so it still gets its single showing later.
 */
class ClipboardSuggestionLifetime {

    enum class State { IDLE, ARMED, SHOWN }

    var state: State = State.IDLE
        private set

    /** The copied snippet still eligible to be offered, or null. */
    var text: String? = null
        private set

    val isOfferable: Boolean
        get() = state != State.IDLE && !text.isNullOrBlank()

    /** A new copy always re-arms the chip, even in the middle of a keyboard session. */
    fun onCopied(copiedText: String) {
        if (copiedText.isBlank()) return
        text = copiedText
        state = State.ARMED
    }

    /** The chip is on screen now; it has had its one showing. */
    fun onChipRendered() {
        if (state == State.ARMED) state = State.SHOWN
    }

    /** Tapped: the copy is spent. */
    fun onChipUsed() = clear()

    /** He started typing, so the chip is no longer wanted (same behaviour as before). */
    fun onTypedKey() = clear()

    /**
     * The keyboard window went away. If the chip had been shown, that showing is spent and
     * it must not reappear on the next keyboard show.
     */
    fun onKeyboardHidden() {
        if (state == State.SHOWN) clear()
    }

    fun clear() {
        state = State.IDLE
        text = null
    }
}
