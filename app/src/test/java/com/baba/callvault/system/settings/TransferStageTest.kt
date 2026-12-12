/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.settings.DeletingSettings.Id
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A design §2.7: the new-phone card offers the old phone's deleting settings in a second step, never silently. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferStageTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val raw get() = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        raw.edit().clear().commit()
        context.getSharedPreferences("cv_transfer_snapshot", Context.MODE_PRIVATE).edit().clear().commit()
        TransferSnapshot.file(context).delete()
    }

    @After
    fun tearDown() { TransferSnapshot.file(context).delete() }

    /** An old phone with [configure] applied, snapshotted, then a brand new phone with an open offer. */
    private fun newPhoneWithOffer(configure: AppPreferences.() -> Unit) {
        AppPreferences(context).apply(configure)
        TransferSnapshot.write(context)
        raw.edit().clear().commit()
        TransferSnapshot.noteFirstLaunch(context)
        assertTrue(TransferSnapshot.isOfferPending(context))
    }

    private fun oldPhoneWithCleanup() = newPhoneWithOffer {
        setRetentionTimeHour(4)
        setRetentionLocalDays(30)
        setStorageCapBytes(1L shl 30)
    }

    @Test
    fun `yes applies the harmless settings, keeps the offer open and asks about the deleting ones`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        assertEquals(4, AppPreferences(context).getRetentionTimeHour())
        assertEquals(0, AppPreferences(context).getRetentionLocalDays())
        assertTrue(TransferSnapshot.isOfferPending(context))
        val card = TransferSnapshot.card(context) as TransferSnapshot.Card.Deleting
        assertEquals(listOf(Id.KEEP_LOCAL, Id.SPACE_LIMIT), card.lines.map { it.id })
    }

    @Test
    fun `an old phone with no deleting setting closes the offer at the first answer`() {
        newPhoneWithOffer { setRetentionTimeHour(4) }
        TransferSnapshot.use(context)
        assertFalse(TransferSnapshot.isOfferPending(context))
        assertEquals(TransferSnapshot.Card.Hidden, TransferSnapshot.card(context))
    }

    @Test
    fun `Ask with keep, and delete-if-unanswered with mode keep, are applied at the first answer`() {
        newPhoneWithOffer {
            setAfterCallMode(AppPreferences.AfterCallMode.ASK)
            setAfterCallUnanswered(AppPreferences.AfterCallUnanswered.KEEP)
        }
        TransferSnapshot.use(context)
        assertEquals(AppPreferences.AfterCallMode.ASK, AppPreferences(context).getAfterCallMode())
        assertFalse(TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `the pair is withheld by its deleting half and asked about`() {
        newPhoneWithOffer {
            setAfterCallMode(AppPreferences.AfterCallMode.ASK)
            setAfterCallUnanswered(AppPreferences.AfterCallUnanswered.DELETE_AFTER_24H)
        }
        TransferSnapshot.use(context)
        assertEquals(AppPreferences.AfterCallMode.ASK, AppPreferences(context).getAfterCallMode())
        assertEquals(AppPreferences.AfterCallUnanswered.KEEP, AppPreferences(context).getAfterCallUnanswered())
        assertEquals(listOf(Id.ASK_AND_DELETE), (TransferSnapshot.card(context) as TransferSnapshot.Card.Deleting).lines.map { it.id })
    }

    @Test
    fun `use my old phone's writes only the deleting keys and never a setting changed since the first answer`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        val shown = (TransferSnapshot.card(context) as TransferSnapshot.Card.Deleting).lines
        AppPreferences(context).setRetentionTimeHour(9) // the user changed it after stage 1
        assertTrue(TransferSnapshot.useDeleting(context, shown))
        val now = AppPreferences(context)
        assertEquals(30, now.getRetentionLocalDays())
        assertEquals(1L shl 30, now.getStorageCapBytes())
        assertEquals("stage 1 is not applied again", 9, now.getRetentionTimeHour())
        assertFalse(TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `keep this phone's writes nothing, closes the offer and lets the snapshot follow this phone`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        TransferSnapshot.keepThisPhone(context)
        assertEquals(0, AppPreferences(context).getRetentionLocalDays())
        assertFalse(TransferSnapshot.isOfferPending(context))
        assertTrue(TransferSnapshot.write(context))
    }

    @Test
    fun `the snapshot is not rewritten while the second question is open`() {
        oldPhoneWithCleanup()
        val before = TransferSnapshot.file(context).readText()
        TransferSnapshot.use(context)
        assertFalse(TransferSnapshot.write(context))
        assertEquals(before, TransferSnapshot.file(context).readText())
    }

    @Test
    fun `a second question nobody answered for 14 days closes and tells once, a clock moved back never expires it`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        val now = System.currentTimeMillis()
        assertTrue(TransferSnapshot.card(context, now - 86_400_000L) is TransferSnapshot.Card.Deleting)
        assertTrue(TransferSnapshot.card(context, now + 13L * 86_400_000L) is TransferSnapshot.Card.Deleting)
        assertEquals(TransferSnapshot.Card.Notice(unreadable = false), TransferSnapshot.card(context, now + 15L * 86_400_000L))
        assertFalse(TransferSnapshot.isOfferPending(context))
        assertEquals(0, AppPreferences(context).getRetentionLocalDays())
        TransferSnapshot.noticeSeen(context)
        assertEquals(TransferSnapshot.Card.Hidden, TransferSnapshot.card(context, now + 16L * 86_400_000L))
    }

    @Test
    fun `a snapshot that cannot be read at the second question closes with the unreadable notice`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        TransferSnapshot.file(context).writeText("{nope")
        assertEquals(TransferSnapshot.Card.Notice(unreadable = true), TransferSnapshot.card(context))
        assertFalse(TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `a deleting setting that moved after the card showed its lines is asked again and nothing is written`() {
        oldPhoneWithCleanup()
        TransferSnapshot.use(context)
        val shown = (TransferSnapshot.card(context) as TransferSnapshot.Card.Deleting).lines
        AppPreferences(context).setStorageCapBytes(1L shl 20) // a row changed the cap before the tap landed

        assertFalse(TransferSnapshot.useDeleting(context, shown))

        assertEquals(0, AppPreferences(context).getRetentionLocalDays())
        assertEquals(1L shl 20, AppPreferences(context).getStorageCapBytes())
        assertTrue("still open, the card re-derives", TransferSnapshot.isOfferPending(context))
        assertEquals("the cap is no longer stricter, so only the period is asked", listOf(Id.KEEP_LOCAL), (TransferSnapshot.card(context) as TransferSnapshot.Card.Deleting).lines.map { it.id })
    }
}
