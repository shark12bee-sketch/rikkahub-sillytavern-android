package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI

class RestoredAttachmentUrlsTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val old = "file:///data/user/0/org.example.app/files/"
    private val debug = "file:///data/data/org.example.app.debug/files/"

    private fun fixture(vararg paths: String): RestoredAttachmentUrls {
        val staged = temp.newFolder("staged")
        for (path in paths) File(staged, path).apply { parentFile.mkdirs(); writeText("attachment") }
        return RestoredAttachmentUrls(staged, temp.newFolder("files"))
    }

    @Test fun mixedPackagesAndNestedToolsPreserveMetadataAndText() {
        val urls = fixture("upload/a.jpg", "upload/b.mp4", "upload/c.wav", "media_creation/sub/d #.pdf")
        val source = """[{"parts":[
            {"type":"image","url":"${old}upload/a.jpg","extra":1},
            {"type":"video","url":"${debug}upload/b.mp4"},
            {"type":"text","text":"${old}upload/a.jpg"},
            {"type":"tool","toolName":"test","toolCallId":"1","input":"{}","output":[
                {"type":"audio","url":"${debug}upload/c.wav"},
                {"type":"document","fileName":"d","url":"${old}media_creation/sub/d%20%23.pdf"}
            ]}
        ]}]"""
        val mapped = requireNotNull(ForeignBackupCompat.sanitizeMessagesJson(source, json, urls))
        val dest = File(temp.root, "files").toURI().rawPath
        val expected = source.replace("\"url\":\"$old", "\"url\":\"file://$dest")
            .replace(debug, "file://$dest")
        assertEquals(json.parseToJsonElement(expected), json.parseToJsonElement(mapped))
        assertNull(ForeignBackupCompat.sanitizeMessagesJson(mapped, json, urls))
        assertNull(ForeignBackupCompat.sanitizeMessagesJson(source, json))
    }

    @Test fun samePackageAndValidLocalFileStayUnchanged() {
        val urls = fixture("upload/a.jpg")
        val valid = temp.newFile("existing.jpg").toURI().toString()
        assertEquals(valid, urls.remap(valid))
        val current = RestoredAttachmentUrls(File(temp.root, "staged"), File(URI(old)))
        assertEquals(old + "upload/a.jpg", current.remap(old + "upload/a.jpg"))
    }

    @Test fun missingAttachmentNeverUsesAnotherDirectoryOrExistingTarget() {
        val urls = fixture("upload/a.jpg")
        val missing = "media_creation/sub/a.jpg"
        File(temp.root, "files/$missing").apply { parentFile.mkdirs(); writeText("unrelated") }
        assertEquals(old + missing, urls.remap(old + missing))
        assertEquals(debug + "upload/gone.jpg", urls.remap(debug + "upload/gone.jpg"))
    }

    @Test fun externalRemoteInlineAndEscapingPathsStayUnchanged() {
        val urls = fixture("upload/a.jpg")
        for (url in listOf("https://example.org/a.jpg", "data:image/jpeg;base64,AA==",
            "file:///storage/emulated/0/files/upload/a.jpg", "content://example/a.jpg",
            old + "upload/../upload/a.jpg", old + "upload/%2e%2e/upload/a.jpg",
            old + "upload%2Fa.jpg", old + "upload/a.jpg?query")) {
            assertEquals(url, urls.remap(url))
        }
    }
}
