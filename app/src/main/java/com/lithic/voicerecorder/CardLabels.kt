package com.lithic.voicerecorder

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/**
 * What the settings screen says of the save folder's card ([CardKnown]): whether it holds files
 * of 4 GB and how the app knows (what phone check 9 reads, without adb); and its offer to forget
 * what a take found. Shared with the video recorder; this app's strings say "a WAV take".
 */
object CardLabels {

    /** [known] in words; null [known]: the folder isn't on a card. */
    fun of(context: Context, known: CardKnown?): String =
        context.getString(labelOf(known), known?.type?.let(CardFiles::typeName) ?: "?")

    /** The string that says [known]: its file system, if it takes one, in its `%1$s`. */
    internal fun labelOf(known: CardKnown?): Int = when (known?.source) {
        null -> R.string.card_none
        CardKnown.Source.MOUNT -> if (known.bigFiles == true) R.string.card_mount_big else R.string.card_mount_fat32
        CardKnown.Source.MEMORY -> if (known.bigFiles == true) R.string.card_found_big else R.string.card_found_fat32
        CardKnown.Source.REFUSED -> R.string.card_refused
        CardKnown.Source.NONE -> if (known.key != null) R.string.card_unknown else R.string.card_unknown_unkept
    }

    /**
     * The key of what a take found about [known]'s card, which the screen offers to forget: only
     * where it is what the app goes by (not where the card's mount says, or nothing is kept).
     */
    internal fun forgettable(known: CardKnown?): String? = when (known?.source) {
        CardKnown.Source.MEMORY, CardKnown.Source.REFUSED -> known.key
        else -> null
    }

    /**
     * Asks whether to forget what takes found about [known]'s card, and does ([forget], then
     * [forgotten]) if so; says there is nothing to forget, if there isn't.
     */
    fun offerToForget(context: Context, known: CardKnown?, forget: (key: String) -> Unit, forgotten: () -> Unit) {
        val key = forgettable(known)
        if (key == null) {
            Toast.makeText(context, R.string.card_nothing_to_forget, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.card_forget_title)
            .setMessage(R.string.card_forget_message)
            .setPositiveButton(R.string.card_forget) { _, _ ->
                forget(key)
                forgotten()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
