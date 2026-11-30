package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the settings screen says of the save folder's card, and what it offers to forget. */
class CardLabelsTest {

    private fun known(source: CardKnown.Source, bigFiles: Boolean?, key: String? = "1234-ABCD/1000") =
        CardKnown("1234-ABCD", "exfat", key, bigFiles, source, "")

    @Test
    fun eachWayOfKnowingHasItsWords() {
        assertEquals(R.string.card_none, CardLabels.labelOf(null))
        assertEquals(R.string.card_mount_big, CardLabels.labelOf(known(CardKnown.Source.MOUNT, true)))
        assertEquals(R.string.card_mount_fat32, CardLabels.labelOf(known(CardKnown.Source.MOUNT, false)))
        assertEquals(R.string.card_found_big, CardLabels.labelOf(known(CardKnown.Source.MEMORY, true)))
        assertEquals(R.string.card_found_fat32, CardLabels.labelOf(known(CardKnown.Source.MEMORY, false)))
        assertEquals(R.string.card_refused, CardLabels.labelOf(known(CardKnown.Source.REFUSED, false)))
        assertEquals(R.string.card_unknown, CardLabels.labelOf(known(CardKnown.Source.NONE, null)))
        assertEquals(R.string.card_unknown_unkept, CardLabels.labelOf(known(CardKnown.Source.NONE, null, key = null)))
    }

    @Test
    fun onlyWhatATakeFoundIsOfferedToBeForgotten() {
        assertEquals("1234-ABCD/1000", CardLabels.forgettable(known(CardKnown.Source.MEMORY, true)))
        assertEquals("1234-ABCD/1000", CardLabels.forgettable(known(CardKnown.Source.REFUSED, false)))
        // What the mount says isn't the app's to forget, and nothing is kept for a card not known.
        assertNull(CardLabels.forgettable(known(CardKnown.Source.MOUNT, true)))
        assertNull(CardLabels.forgettable(known(CardKnown.Source.NONE, null)))
        assertNull(CardLabels.forgettable(null))
    }
}
