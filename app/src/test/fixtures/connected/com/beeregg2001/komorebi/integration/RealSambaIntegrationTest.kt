package com.beeregg2001.komorebi.integration

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.beeregg2001.komorebi.data.SettingsRepository
import com.beeregg2001.komorebi.viewmodel.SmbViewModel
import com.beeregg2001.komorebi.viewmodel.SmbServer
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import com.beeregg2001.komorebi.ui.video.smb.player.SmbContextBuilder
import com.beeregg2001.komorebi.ui.video.smb.player.SmbDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Real Samba server, authenticated SMB2/3, signing required by the server. */
@RunWith(AndroidJUnit4::class)
class RealSambaIntegrationTest {
    @Test
    fun signedSmbDirectoryAndChild() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val settings = SettingsRepository(app)
        val previous = settings.smbServerList.first()
        val store = ViewModelStore()
        try {
            val server = SmbServer(name = "Fixture", ip = "10.0.2.2/fixture",
                port = "1445", user = "komorebi_ci", password = "fixture-only-password")
            settings.saveString(SettingsRepository.SMB_SERVER_LIST, Gson().toJson(listOf(server)))
            val vm = withContext(Dispatchers.Main) {
                val factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                        SmbViewModel(settings, app) as T
                }
                ViewModelProvider(store, factory)[SmbViewModel::class.java].also { it.initSmb() }
            }
            val root = withTimeout(20000) {
                vm.fileList.first { items -> items.any { it.name == "sample.ts" } }
            }
            assertEquals(setOf("child", "sample.ts"), root.map { it.name }.toSet())
            val child = root.single { it.name == "child" }
            assertTrue(child.isDirectory)
            withContext(Dispatchers.Main) { vm.loadDirectory(child.path) }
            val nested = withTimeout(20000) {
                vm.fileList.first { items -> items.any { it.name == "nested.ts" } }
            }
            assertEquals(setOf("nested.ts"), nested.map { it.name }.toSet())
            assertEquals(null, vm.errorMessage.value)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
            settings.saveString(SettingsRepository.SMB_SERVER_LIST, previous)
        }
    }

    @Test
    fun signedSmbReadAndSeek() {
        val expected = ByteArray(188 * 16) { (it % 251).toByte() }
        val context = SmbContextBuilder.build("komorebi_ci", "fixture-only-password")
        val source = SmbDataSource(context)
        val uri = Uri.parse("smb://10.0.2.2:1445/fixture/sample.ts")
        try {
            assertEquals(expected.size.toLong(), source.open(DataSpec(uri)))
            val bytes = ByteArray(188)
            assertEquals(bytes.size, source.read(bytes, 0, bytes.size))
            assertArrayEquals(expected.copyOfRange(0, 188), bytes)
            source.close()
            val position = 188L * 7
            assertEquals(expected.size.toLong() - position,
                source.open(DataSpec.Builder().setUri(uri).setPosition(position).build()))
            assertEquals(bytes.size, source.read(bytes, 0, bytes.size))
            assertArrayEquals(expected.copyOfRange(position.toInt(), position.toInt() + 188), bytes)
        } finally {
            source.close()
            context.close()
        }
    }
}
