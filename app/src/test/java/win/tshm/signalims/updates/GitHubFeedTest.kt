package win.tshm.signalims.updates

import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class GitHubFeedTest {
    private val latest = URI(LATEST)
    private val root = "https://github.com/tsenilov/signal-ims/releases"
    private val tag = "$root/download/v0.11.0"
    private val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?sig=example"
    private val line = "signal-ims-v1 23 0.11.0 4096 " + "b".repeat(64)

    @Test fun resolvesOnlyExpectedReleaseArtifacts() {
        assertEquals("$root/latest/download/latest.txt", LATEST)
        val versioned = redirect(latest, "$tag/latest.txt")
        assertEquals(URI(asset), redirect(versioned, asset))
        val release = readMetadata((line + "\n").byteInputStream(), versioned)
        assertEquals(release, readMetadata(line.byteInputStream(), latest))
        assertEquals("$tag/signal-ims-0.11.0.apk", release.assetUrl())
        assertEquals(URI(asset), redirect(URI(release.assetUrl()), asset))
        assertEquals("$root/tag/v0.11.0", releasePage(release.version))
    }

    @Test fun staleMetadataCannotSelectAnApkFromAnotherTag() {
        val newerTag = redirect(latest, "$root/download/v0.11.1/latest.txt")
        assertThrows(IllegalArgumentException::class.java) {
            readMetadata(line.byteInputStream(), newerTag)
        }
    }

    @Test fun noHostConfusionOrCrossRepositoryRedirects() {
        for (bad in listOf(asset.replace("https:", "http:"), asset.replace(".com/", ".com.example/"),
            asset.replace("https://", "https://user@"), asset.replace(".com/", ".com:444/"),
            "https://github.com/another/project/releases/download/v1.0.0/latest.txt",
            "$tag/other.apk", "https://127.0.0.1/latest.txt", "$tag/latest.txt#fragment",
            "$tag/latest.txt?extra", asset.replace("github-production-release-asset", "other"))) {
            assertThrows(IllegalArgumentException::class.java) { redirect(latest, bad) }
        }
    }

    @Test fun rejectsOversizeChunkedMetadataAndMalformedRecords() {
        for (bad in listOf("", line + "\n" + line, line + " ".repeat(512), line.replace(" 23 ", " -2 "))) {
            assertThrows(IllegalArgumentException::class.java) { readMetadata(bad.byteInputStream(), latest) }
        }
    }
}
