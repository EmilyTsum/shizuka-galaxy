// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.ui

import android.content.Context
import android.widget.Toast

internal object Toasts {
    fun show(context: Context, text: CharSequence) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun show(context: Context, res: Int) = Toast.makeText(context, res, Toast.LENGTH_LONG).show()
}
