package com.amrrady.keystar

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.amrrady.keystar.CustomKeyboardService.EnterActionType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The enter key's action for a field.
 *
 * What the field declares in its EditorInfo is the answer. The heuristics that recognise a search
 * box from its hint, its view id or its package are for fields that declare nothing, and they must
 * never override a field that asked for Done: a notes app with a Done button must not end up with a
 * magnifier on its enter key.
 */
class EnterKeyPolicyTest {

    private fun action(
        imeOptions: Int = 0,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        actionId: Int = 0,
        hint: String = "",
        label: String = "",
        field: String = "",
        privateIme: String = "",
        pkg: String = ""
    ): EnterActionType = EnterKeyPolicy.actionFor(
        imeOptions = imeOptions,
        inputType = inputType,
        actionId = actionId,
        hintText = hint,
        actionLabel = label,
        fieldName = field,
        privateImeOptions = privateIme,
        packageName = pkg
    )

    // ---------- the field's own declaration wins ----------

    @Test
    fun aDoneFieldShowsDoneEvenWhenItsHintMentionsSearch() {
        // The reported bug: a plain notes field with a Done button came out as a magnifier.
        assertEquals(
            EnterActionType.DONE,
            action(imeOptions = EditorInfo.IME_ACTION_DONE, hint = "Search notes", field = "note_title")
        )
    }

    @Test
    fun aDoneFieldShowsDoneEvenWithASearchLookingViewId() {
        assertEquals(
            EnterActionType.DONE,
            action(imeOptions = EditorInfo.IME_ACTION_DONE, field = "search_src_text")
        )
    }

    @Test
    fun aDoneFieldShowsDoneEvenInASearchLookingPackage() {
        assertEquals(
            EnterActionType.DONE,
            action(imeOptions = EditorInfo.IME_ACTION_DONE, pkg = "com.google.android.googlequicksearchbox")
        )
    }

    @Test
    fun aDeclaredActionBeatsTheSearchVariation() {
        assertEquals(
            EnterActionType.DONE,
            action(
                imeOptions = EditorInfo.IME_ACTION_DONE,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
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

    // ---------- a plain text field never gets a search key ----------

    @Test
    fun aPlainTextFieldWithNoActionGetsTheReturnKey() {
        assertEquals(EnterActionType.NEWLINE, action(inputType = InputType.TYPE_CLASS_TEXT, hint = "Title"))
    }

    @Test
    fun aMultilineNoteGetsTheReturnKey() {
        assertEquals(
            EnterActionType.NEWLINE,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, hint = "Note")
        )
    }

    @Test
    fun theNoEnterActionFlagGetsTheReturnKey() {
        assertEquals(
            EnterActionType.NEWLINE,
            action(imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION, hint = "Note")
        )
    }

    @Test
    fun anActionOfNoneIsNotADeclaration() {
        assertEquals(
            EnterActionType.NEWLINE,
            action(imeOptions = EditorInfo.IME_ACTION_NONE, hint = "Title")
        )
    }

    // ---------- a real search field still comes out as search ----------

    @Test
    fun aSearchBoxThatDeclaresNothingIsStillFoundByItsHint() {
        assertEquals(EnterActionType.SEARCH, action(hint = "Search"))
        assertEquals(EnterActionType.SEARCH, action(hint = "Ask Meta AI or Search"))
    }

    @Test
    fun aFilterFieldThatDeclaresNothingIsStillSearch() {
        assertEquals(
            EnterActionType.SEARCH,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER)
        )
    }

    @Test
    fun aSearchViewIdThatDeclaresNothingIsStillSearch() {
        assertEquals(EnterActionType.SEARCH, action(field = "search_src_text"))
    }

    @Test
    fun aDeclaredSearchFieldIsSearch() {
        assertEquals(EnterActionType.SEARCH, action(imeOptions = EditorInfo.IME_ACTION_SEARCH))
    }

    // ---------- the other field shapes ----------

    @Test
    fun aChatFieldGetsSendAndAUrlBarGetsGo() {
        assertEquals(
            EnterActionType.SEND,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE)
        )
        assertEquals(
            EnterActionType.GO,
            action(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        )
    }
}
