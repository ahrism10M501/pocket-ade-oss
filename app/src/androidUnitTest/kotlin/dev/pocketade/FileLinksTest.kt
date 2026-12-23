package dev.pocketade

import org.junit.Assert.*
import org.junit.Test

class FileLinksTest {
    @Test fun markdownPreservesAngleDestinationsAndDropsOptionalTitles() {
        assertEquals("docs/my report.pptx", markdownDestination("<docs/my report.pptx> \"slides\""))
        assertEquals("file:///repo/a%20b.pdf", markdownDestination("file:///repo/a%20b.pdf \"PDF\""))
        assertEquals("docs/a b.pdf", markdownDestination("docs/a\\ b.pdf"))
        val text = inlineMarkdown("[슬라이드](<docs/my report.pptx> \"title\")")
        val link = text.getLinkAnnotations(0, text.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url
        assertEquals("docs/my report.pptx", link.url)
    }
    @Test fun pcDestinationsPreserveSpacesPlusAndUnicode() {
        assertEquals(AppLink.PcFile("/repo/한글 report+1.pdf"), appLink("file:///repo/%ED%95%9C%EA%B8%80%20report+1.pdf"))
        assertEquals(AppLink.PcFile("artifacts/screen shot.png"), appLink("artifacts/screen shot.png"))
        assertEquals(AppLink.PcFile("/repo/part%20.pdf"), appLink("file:///repo/part%2520.pdf"))
        assertEquals(AppLink.PcFile("../report.pptx"), appLink("../report.pptx"))
        assertEquals(AppLink.PcFile("/repo/build.apk"), appLink("file://localhost/repo/build.apk"))
        assertEquals(AppLink.PcFile("/repo/draft#1:42"), appLink("file:///repo/draft%231%3A42"))
    }

    @Test fun sourceLineSuffixIsRemovedOnlyForPcPaths() {
        assertEquals(AppLink.PcFile("/repo/a.kt"), appLink("/repo/a.kt:42:3"))
        assertEquals(AppLink.PcFile("docs/readme.md"), appLink("docs/readme.md#L12-L18"))
        assertEquals(AppLink.External("https://example.test/a:42#L9"), appLink("https://example.test/a:42#L9"))
        assertEquals(AppLink.External("mailto:person@example.test"), appLink("mailto:person@example.test"))
        assertEquals(AppLink.External("https://example.test/file.pdf"), appLink("//example.test/file.pdf"))
    }

    @Test fun remoteAndMalformedFileUrisAreRejected() {
        listOf("file://other-pc/repo/a.pdf", "file://user@localhost/repo/a.pdf", "file://localhost:22/repo/a.pdf",
            "file:relative.pdf", "file:///repo/%00.pdf", "file:///repo/%0A.pdf", "file:///repo/%GG.pdf",
            "javascript:alert(1)", "intent://open", "sandbox:/mnt/data/out.pdf", "#section", "", "/repo/a.pdf?download=1")
            .forEach { assertTrue(it, appLink(it) is AppLink.Unsupported) }
    }

    @Test fun pcWebAddressesGoThroughTheTunnel() {
        assertEquals(AppLink.PcWeb(false, 3000, "/"), appLink("http://localhost:3000"))
        assertEquals(AppLink.PcWeb(false, 5173, "/a/b?x=1#top"), appLink("http://127.0.0.1:5173/a/b?x=1#top"))
        assertEquals(AppLink.PcWeb(false, 8000, "/"), appLink("http://0.0.0.0:8000/"))
        assertEquals(AppLink.PcWeb(true, 8443, "/"), appLink("https://[::1]:8443/"))
        assertEquals(AppLink.PcWeb(false, 80, "/docs"), appLink("HTTP://LocalHost/docs"))
        assertEquals(AppLink.External("http://localhost.example.test:3000/"), appLink("http://localhost.example.test:3000/"))
        assertEquals(AppLink.External("http://user@localhost:3000/"), appLink("http://user@localhost:3000/"))
        assertTrue(appLink("http://localhost:99999/") is AppLink.Unsupported)
    }
}
