package com.taostudio.tapaccounting

import androidx.core.graphics.PathParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.Inflater
import javax.xml.parsers.DocumentBuilderFactory

class VectorDrawableValidationTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val validColorRegex = Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")

    private fun resolveDrawableDir(): File {
        val candidates = listOf(
            File("src/main/res/drawable"),
            File("app/src/main/res/drawable")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate res/drawable from ${File(".").absolutePath}")
    }

    @Test
    fun allVectorDrawables_haveValidPathDataAndArcParameters() {
        val drawableDir = resolveDrawableDir()
        val xmlFiles = drawableDir.listFiles { f -> f.isFile && f.extension == "xml" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected drawable XML files", xmlFiles.isNotEmpty())

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val errors = mutableListOf<String>()
        var vectorCount = 0

        for (file in xmlFiles) {
            val doc = dbf.newDocumentBuilder().parse(file)
            val root = doc.documentElement ?: continue
            if (root.localName != "vector" && root.tagName != "vector") continue
            vectorCount++

            val vw = root.getAttributeNS(androidNs, "viewportWidth").toFloatOrNull()
            val vh = root.getAttributeNS(androidNs, "viewportHeight").toFloatOrNull()
            if (vw == null || vw <= 0f || vh == null || vh <= 0f) {
                errors += "${file.name}: invalid viewport ${vw}x${vh}"
            }

            val paths = root.getElementsByTagName("path")
            if (paths.length == 0) {
                errors += "${file.name}: vector contains no <path> elements"
            }

            for (i in 0 until paths.length) {
                val pathEl = paths.item(i) as? Element ?: continue
                val pathData = pathEl.getAttributeNS(androidNs, "pathData")
                if (pathData.isBlank()) {
                    errors += "${file.name} path[$i]: empty android:pathData"
                    continue
                }

                // 1. Validate with AndroidX PathParser (mirrors Android runtime VectorDrawable PathParser)
                val nodes = runCatching { PathParser.createNodesFromPathData(pathData) }
                    .onFailure { t ->
                        errors += "${file.name} path[$i]: PathParser threw ${t.javaClass.simpleName}: ${t.message}"
                    }
                    .getOrNull()

                if (nodes != null) {
                    if (nodes.isEmpty()) {
                        errors += "${file.name} path[$i]: PathParser returned 0 nodes"
                    }
                    for (node in nodes) {
                        val type = node.mType
                        val params = node.mParams
                        if (type == 'a' || type == 'A') {
                            if (params.isEmpty() || params.size % 7 != 0) {
                                errors += "${file.name} path[$i]: arc '$type' has ${params.size} params (must be non-empty multiple of 7) in \"$pathData\""
                            } else {
                                var k = 0
                                while (k < params.size) {
                                    val largeArc = params[k + 3]
                                    val sweep = params[k + 4]
                                    if ((largeArc != 0f && largeArc != 1f) || (sweep != 0f && sweep != 1f)) {
                                        errors += "${file.name} path[$i]: arc '$type' has invalid flags ($largeArc, $sweep) in \"$pathData\""
                                    }
                                    k += 7
                                }
                            }
                        }
                    }
                }

                // 2. Guard against compact SVG arc flags (e.g. 0022, 01.471, 00-2)
                val arcCmdRegex = Regex("([aA])([^a-zA-Z]*)")
                for (match in arcCmdRegex.findAll(pathData)) {
                    val args = match.groupValues[2]
                    val tokens = Regex("[-+]?(?:\\d*\\.\\d+|\\d+\\.?)(?:[eE][-+]?\\d+)?")
                        .findAll(args)
                        .map { it.value }
                        .toList()
                    if (tokens.isEmpty() || tokens.size % 7 != 0) {
                        errors += "${file.name} path[$i]: arc '${match.groupValues[1]}' tokenized into ${tokens.size} numbers ($tokens) in \"$args\""
                    } else {
                        var k = 0
                        while (k < tokens.size) {
                            val f1 = tokens[k + 3]
                            val f2 = tokens[k + 4]
                            if ((f1 != "0" && f1 != "1") || (f2 != "0" && f2 != "1")) {
                                errors += "${file.name} path[$i]: arc flags must be single-digit '0'/'1' separated by spaces, got ($f1, $f2) in \"$args\""
                            }
                            k += 7
                        }
                    }
                }

                // 3. Validate colors
                for (attr in listOf("fillColor", "strokeColor")) {
                    val colorVal = pathEl.getAttributeNS(androidNs, attr)
                    if (colorVal.isNotEmpty() &&
                        !validColorRegex.matches(colorVal) &&
                        !colorVal.startsWith("@color/") &&
                        !colorVal.startsWith("@android:color/")
                    ) {
                        errors += "${file.name} path[$i]: invalid $attr='$colorVal'"
                    }
                }
            }
        }

        assertTrue("Expected vector drawables in $drawableDir", vectorCount > 0)
        assertTrue("VectorDrawable validation errors:\n${errors.joinToString("\n")}", errors.isEmpty())
    }

    @Test
    fun buildProbeImageBytes_returnsValidPngImage() {
        val bytes = buildProbeImageBytes()
        assertFalse(bytes.isEmpty())

        // PNG signature: 89 50 4E 47 0D 0A 1A 0A
        val pngMagic = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        assertTrue(bytes.size > pngMagic.size)
        assertArrayEquals(pngMagic, bytes.copyOfRange(0, pngMagic.size))

        // Parse PNG chunks: expect IHDR (32x32, 8-bit RGB), decompressible IDAT, and IEND
        val buf = ByteBuffer.wrap(bytes, 8, bytes.size - 8)
        var ihdrWidth = 0
        var ihdrHeight = 0
        val idatStream = ByteArrayOutputStream()
        var sawIend = false

        while (buf.hasRemaining()) {
            val len = buf.int
            val typeBytes = ByteArray(4).also { buf.get(it) }
            val type = String(typeBytes, Charsets.US_ASCII)
            val data = ByteArray(len).also { buf.get(it) }
            buf.int // CRC
            when (type) {
                "IHDR" -> {
                    val ihdr = ByteBuffer.wrap(data)
                    ihdrWidth = ihdr.int
                    ihdrHeight = ihdr.int
                }
                "IDAT" -> idatStream.write(data)
                "IEND" -> sawIend = true
            }
        }

        assertTrue("PNG dimensions should be >= 16x16", ihdrWidth >= 16 && ihdrHeight >= 16)
        assertTrue("PNG should contain IEND chunk", sawIend)

        val inflater = Inflater()
        inflater.setInput(idatStream.toByteArray())
        val raw = ByteArray(ihdrHeight * (1 + ihdrWidth * 3))
        val inflated = inflater.inflate(raw)
        inflater.end()
        assertEquals(raw.size, inflated)
    }
}
