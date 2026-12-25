package com.karga.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import com.karga.android.ui.attach.ShareFiles
import com.karga.android.ui.attach.ShareIntake
import com.karga.android.ui.attach.Shared
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BL-20: a share from another app reaches [ShareIntake] from the real activity, on a cold start and on a running
 * app. The read outlives the activity that started it, so a recreate in the middle of it loses nothing; an intent
 * Android hands over again (a recreate, a return from the recents list) shares nothing twice; two shares in a row
 * are both kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = MainActivityShareTest.App::class)
class MainActivityShareTest {
    /** The real app; WorkManager answers the runtime's fallback scheduling and runs nothing of it here. */
    class App : KargaApplication(), Configuration.Provider {
        override val workManagerConfiguration: Configuration get() = Configuration.Builder().setExecutor { }.build()
    }

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val files = ShareFiles()

    @Before
    fun install() {
        ShareIntake.clear()
        files.install(app)
    }

    @After
    fun clear() = ShareIntake.clear()

    private fun picture(path: String): Uri = files.add(path, byteArrayOf(1), name = path)

    private fun share(vararg uris: Uri, text: String? = null): Intent =
        Intent(app, MainActivity::class.java).apply {
            action = if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
            type = "image/jpeg"
            text?.let { putExtra(Intent.EXTRA_TEXT, it) }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
        }

    /** A cold start with [intent]; [saved] is a recreate (the theme, a rotation), as Android hands it to onCreate. */
    private fun cold(intent: Intent, saved: Bundle? = null) =
        Robolectric.buildActivity(MainActivity::class.java, intent).create(saved).start().resume().visible()

    /** Waits until the intake holds what the test expects, as the activity's read lands on its own threads. */
    private fun awaitIntake(size: Int) {
        val end = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(20)
        while (ShareIntake.pending.value.size < size) {
            if (System.currentTimeMillis() > end) throw AssertionError("the intake holds ${ShareIntake.pending.value}, not $size items")
            settle(20)
        }
        settle(200)
    }

    /** Lets time pass and the main looper run what was posted to it meanwhile. */
    private fun settle(ms: Long) {
        Thread.sleep(ms)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a share on a cold start is read into the intake, its text and its picture, and the intent is consumed`() {
        val uri = picture("cold.jpg")
        val controller = cold(share(uri, text = "see this"))
        awaitIntake(2)
        val items = ShareIntake.pending.value
        assertEquals(Shared.Text("see this"), items[0])
        assertEquals("cold.jpg", (items[1] as Shared.Attachment).name)
        assertEquals("its action is taken out, so a later delivery is not a share", null, controller.get().intent.action)
    }

    @Test
    fun `a share delivered to the running app is read the same`() {
        val controller = cold(Intent(app, MainActivity::class.java))
        assertTrue(ShareIntake.pending.value.isEmpty())
        controller.newIntent(share(picture("warm.jpg")))
        awaitIntake(1)
        assertEquals("warm.jpg", (ShareIntake.pending.value.single() as Shared.Attachment).name)
    }

    @Test
    fun `a recreate during the read loses nothing`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val uri = files.blocking("slow.jpg", gate, entered, name = "slow.jpg")
        val controller = cold(share(uri))
        assertTrue("the read began", entered.await(20, TimeUnit.SECONDS))
        controller.recreate()
        gate.countDown()
        awaitIntake(1)
        assertEquals("slow.jpg", (ShareIntake.pending.value.single() as Shared.Attachment).name)
        assertEquals("once", 1, ShareIntake.pending.value.size)
    }

    @Test
    fun `a redelivered intent shares nothing again`() {
        val uri = picture("again.jpg")
        // a recreate hands onCreate the intent the activity already had
        cold(share(uri), saved = Bundle())
        settle(500)
        assertTrue("a recreate is not a share", ShareIntake.pending.value.isEmpty())
        // a return from the recents list relaunches the activity with its original intent, from history
        cold(share(uri).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        settle(500)
        assertTrue("the recents list is not a share", ShareIntake.pending.value.isEmpty())
        assertEquals("and nothing was read", 0, files.opened(uri))
    }

    @Test
    fun `a consumed intent is not read again by a recreate`() {
        val uri = picture("once.jpg")
        val controller = cold(share(uri))
        awaitIntake(1)
        controller.recreate()
        settle(500)
        assertEquals(listOf("once.jpg"), ShareIntake.pending.value.map { (it as Shared.Attachment).name })
        assertEquals("read once", 1, files.opened(uri))
    }

    @Test
    fun `two shares in a row are both kept, in their order`() {
        val controller = cold(Intent(app, MainActivity::class.java))
        controller.newIntent(share(picture("first.jpg"), text = "first"))
        controller.newIntent(share(picture("second.jpg")))
        awaitIntake(3)
        assertEquals(
            listOf("first", "first.jpg", "second.jpg"),
            ShareIntake.pending.value.map { if (it is Shared.Text) it.text else (it as Shared.Attachment).name },
        )
    }
}
