package com.app.ralaunch.feature.patch.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PortHubPatchRefreshTest {
    @Test fun `a changed patch is noticed without a new version`() {
        val dir = File.createTempFile("patch", "").apply { delete(); mkdirs() }
        val zip = File.createTempFile("patch", ".zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for (n in listOf("patch.json", "Patch.dll")) { z.putNextEntry(ZipEntry(n)); z.write("new $n".toByteArray()); z.closeEntry() }
        }
        File(dir, "patch.json").writeText("new patch.json")
        assertFalse("a file is missing", PatchManager.sameFiles(zip, dir))
        File(dir, "Patch.dll").writeText("old Patch.dll")
        assertFalse("same length, other contents", PatchManager.sameFiles(zip, dir))
        File(dir, "Patch.dll").writeText("new Patch.dll")
        assertTrue(PatchManager.sameFiles(zip, dir))
        dir.deleteRecursively(); zip.delete()
    }
}
