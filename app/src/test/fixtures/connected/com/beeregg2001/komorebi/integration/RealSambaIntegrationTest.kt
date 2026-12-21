package com.beeregg2001.komorebi.integration

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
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
