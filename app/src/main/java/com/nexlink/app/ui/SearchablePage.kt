package com.nexlink.app.ui

import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.fragment.app.Fragment

/** A page with a search box. Leaving the page, or Back, returns it to the full list. */
interface SearchablePage {
    /** Empties the search box. True if there was something to clear. */
    fun clearSearch(): Boolean
}

/** Clears this box, its focus and the keyboard. True if it held any text. */
fun EditText.clearSearchBox(): Boolean {
    val had = !text.isNullOrEmpty()
    if (had) text?.clear()
    clearFocus()
    context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
    return had
}

/** For onStop: true when the user really went elsewhere, not when the screen merely rotated. */
fun Fragment.isLeaving() = activity?.isChangingConfigurations != true
