package com.amrrady.keystar

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.amrrady.keystar.CustomKeyboardService.EnterActionType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The enter key's action for a field.
 *
 * What the field declares in its EditorInfo is the answer. A field that declares nothing gets the
 * ordinary return arrow: the magnifier is only for a declared search action or for a package that is
 * a search surface on its own. A notes app with a Done button must never end up with a magnifier,
 * whatever its hint, its view id or its package is called.
 */
class EnterKeyPolicyTest {

    private fun decide(
        imeOptions: Int = 0,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        actionId: Int = 0,
        hint: String = "",
        label: String = "",
        field: String = "",
        privateIme: String = "",
        pkg: String = ""
    ) = EnterKeyPolicy.decide(
        imeOptions = imeOptions,
        inputType = inputType,
        actionId = actionId,
        hintText = hint,
        actionLabel = label,
        fieldName = field,
        privateImeOptions = privateIme,
        packageName = pkg
    )

    private fun action(
        imeOptions: Int = 0,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        actionId: Int = 0,
        hint: String = "",
        label: String = "",
        field: String = "",
        privateIme: String = "",
        pkg: String = ""
    ): EnterActionType = decide(imeOptions, inputType, actionId, hint, label, field, privateIme, pkg).action

    // ---------- the field's own declaration wins ----------

    @Test
    fun aDoneFieldShowsDoneWhateverElseItLooksLike() {
        // The reported bug: a plain notes field with a Done button came out as a magnifier.
        assertEquals(
            EnterActionType.DONE,
            action(
                imeOptions = EditorInfo.IME_ACTION_DONE,
                hint = "Search notes",
                field = "search_src_text",
                pkg = "com.example.notes"
            )
        )
    }

    @Test
    fun everyDeclaredActionIsFollowed() {
        val cases = listOf(
            EditorInfo.IME_ACTION_SEARCH to EnterActionType.SEARCH,
            EditorInfo.IME_ACTION_GO to EnterActionType.GO,
            EditorInfo.IME_ACTION_SEND to EnterActionType.SEND,
            EditorInfo.IME_ACTION_NEXT to EnterActionType.NEXT,
            EditorInfo.IME_ACTION_PREVIOUS to EnterActionType.PREVIOUS,
            EditorInfo.IME_ACTION_DONE to EnterActionType.DONE
        )
        for ((options, expected) in cases) {
            assertEquals("action $options", expected, action(imeOptions = options))
        }
    }

    @Test
    fun anActionIdCountsWhenImeOptionsSaysNothing() {
        assertEquals(EnterActionType.DONE, action(actionId = EditorInfo.IME_ACTION_DONE))
        assertEquals(EnterActionType.NEXT, action(actionId = EditorInfo.IME_ACTION_NEXT))
    }

    @Test
    fun aDeclaredSearchFieldIsSearch() {
        assertEquals(EnterActionType.SEARCH, action(imeOptions = EditorInfo.IME_ACTION_SEARCH))
    }

    // ---------- a field that declares nothing gets the return arrow ----------

    @Test
    fun aNotesFieldThatDeclaresNothingGetsTheReturnArrow() {
        // His case: a notes app, text in the field, Done in the app's own top bar. Nothing is
        // declared, and a hint or a view id that mentions search must not turn the key.
        assertEquals(
            EnterActionType.NEWLINE,
            action(hint = "Search notes", field = "note_search_field", pkg = "com.example.notes")
        )
    }

    @Test
    fun aSearchLookingHintAloneDoesNotMakeASearchKey() {
        assertEquals(EnterActionType.NEWLINE, action(hint = "Search"))
        assertEquals(EnterActionType.NEWLINE, action(hint = "Ask Meta AI or Search"))
        assertEquals(EnterActionType.NEWLINE, action(label = "Find"))
        assertEquals(EnterActionType.NEWLINE, action(field = "search_src_text"))
        assertEquals(EnterActionType.NEWLINE, action(privateIme = "search"))
    }

    @Test
    fun aPackageWithSearchInItsNameIsNotEnough() {
        assertEquals(EnterActionType.NEWLINE, action(pkg = "com.example.searchnotes"))
        assertEquals(EnterActionType.NEWLINE, action(pkg = "com.example.apps.searchnotes"))
    }

    @Test
    fun aFilterVariationWithNoDeclarationGetsTheReturnArrow() {
        assertEquals(
            EnterActionType.NEWLINE,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER)
        )
    }

    @Test
    fun aPlainTextFieldGetsTheReturnArrow() {
        assertEquals(EnterActionType.NEWLINE, action(inputType = InputType.TYPE_CLASS_TEXT, hint = "Title"))
    }

    @Test
    fun anActionOfNoneIsNotADeclaration() {
        assertEquals(EnterActionType.NEWLINE, action(imeOptions = EditorInfo.IME_ACTION_NONE, hint = "Title"))
    }

    @Test
    fun theNoEnterActionFlagGetsTheReturnArrow() {
        assertEquals(EnterActionType.NEWLINE, action(imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION))
    }

    @Test
    fun aMultilineNoteGetsTheReturnArrow() {
        assertEquals(
            EnterActionType.NEWLINE,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, hint = "Note")
        )
    }

    // ---------- the only other way to the magnifier ----------

    @Test
    fun aSearchAppPackageGetsTheMagnifierWithoutADeclaration() {
        assertEquals(EnterActionType.SEARCH, action(pkg = "com.google.android.googlequicksearchbox"))
        assertEquals(EnterActionType.SEARCH, action(pkg = "com.google.android.apps.search.googleapp"))
    }

    // ---------- the rule is reported for the diagnostic ----------

    @Test
    fun theRuleThatFiredIsReported() {
        assertEquals("declared in imeOptions", decide(imeOptions = EditorInfo.IME_ACTION_DONE).rule)
        assertEquals("declared in actionId", decide(actionId = EditorInfo.IME_ACTION_NEXT).rule)
        assertEquals("search app package", decide(pkg = "com.google.android.googlequicksearchbox").rule)
        assertEquals("no-enter-action flag", decide(imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION).rule)
        assertEquals(
            "multiline field",
            decide(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).rule
        )
        assertEquals("default", decide(hint = "Search").rule)
    }
}
