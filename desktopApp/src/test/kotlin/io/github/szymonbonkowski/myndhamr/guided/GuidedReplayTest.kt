package io.github.szymonbonkowski.myndhamr.guided

import io.github.szymonbonkowski.myndhamr.reconstruction.main as renderScan
import io.github.szymonbonkowski.myndhamr.store.CaptureProject
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class GuidedReplayTest {
    @Test fun replayKeepsSelectedMeasurementsAndNeverMutatesOriginal() {
        val root = createTempDirectory().toFile()
        try {
            val source = root.resolve("input.scan3d")
            val target = root.resolve("subset.scan3d")
            val csv = root.resolve("decisions.csv")
            val poses = listOf(0.0,0.0,.10,.20).mapIndexed { index,x ->
                val id = index+1
                val image = ByteArray(640*480*3/2) { if (id==3) 16 else if (it/7%2==0) 48 else 120 }
                root.resolve("$id.i420").writeBytes(image)
                root.resolve("depth-$id.bin").writeBytes(ByteArray(160*120*2))
                root.resolve("confidence-$id.bin").writeBytes(ByteArray(160*120))
                listOf(id,id*500000000L,"$id.i420",1,0,0,0,0,1,0,0,0,0,1,0,x,0,0,1).joinToString("\t")
            }
            root.resolve("poses.tsv").writeText(poses.joinToString("\n"))
            renderScan(arrayOf(root.path,source.path))
            val original = CaptureProject.readManifest(source)
            val args = arrayOf(source.path,target.path,csv.path)
            main(args)
            assertEquals(2L,CaptureProject.validate(target).keyframes)
            assertEquals(listOf("FIRST","REDUNDANT","DARK","NOVEL"),
                csv.readLines().drop(1).map { it.split(',')[3].trim('"') })
            CaptureProject.visitFrames(target) {
                assertTrue(it.getDepth(0).hasConfidence() && it.getDepth(0).hasDepth())
                assertContentEquals(root.resolve("${it.frameId}.i420").readBytes(),target.resolve(it.rgb.path).readBytes())
            }
            assertFailsWith<IllegalArgumentException> { main(args) }
            assertEquals(original,CaptureProject.readManifest(source))
            assertTrue(CaptureProject.validate(source).valid)
        } finally { root.deleteRecursively() }
    }
}
