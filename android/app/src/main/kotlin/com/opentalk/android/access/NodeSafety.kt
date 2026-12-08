package com.opentalk.android.access

/** Password / hint / size guards for the node the inserter is about to write to (PLAN 8.3). Pure. */
object NodeSafety {
    /** SET_TEXT is skipped when the field already holds more than this many UTF-16 units (copying and re-sending it is not worth it). */
    const val MAX_TEXT_LENGTH = 100_000

    // android.text.InputType constants, inlined so this stays framework-free.
    private const val CLASS_MASK = 0x0000000f
    private const val VARIATION_MASK = 0x00000ff0
    private const val CLASS_TEXT = 0x00000001
    private const val CLASS_NUMBER = 0x00000002
    private const val TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val NUMBER_VARIATION_PASSWORD = 0x00000010

    /** True for the password input-type variations (text, visible text, web, numeric PIN). */
    fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and VARIATION_MASK
        return when (inputType and CLASS_MASK) {
            CLASS_TEXT -> variation == TEXT_VARIATION_PASSWORD || variation == TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TEXT_VARIATION_WEB_PASSWORD
            CLASS_NUMBER -> variation == NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /** A node counts as a password field when the platform flag or the input type says so. */
    fun isSensitive(flaggedPassword: Boolean, inputType: Int): Boolean = flaggedPassword || isPasswordInputType(inputType)

    /** The text to merge into: nothing while the field shows its hint (the hint is not content). */
    fun effectiveText(text: CharSequence?, showingHint: Boolean): CharSequence = if (showingHint || text == null) "" else text

    fun isTooLarge(text: CharSequence): Boolean = text.length > MAX_TEXT_LENGTH
}
