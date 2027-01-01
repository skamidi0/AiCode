package com.aicode.feature.smali

import com.aicode.feature.smali.domain.SmaliDexRoundtrip
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPatchException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmaliDexRoundtripTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dex: File

    @Before fun setUp() {
        dex = SmaliTestFixtures.assembleDex(
            SmaliTestFixtures.BAR_SMALI,
            File(tmp.root, "classes.dex")
        )
    }

    @Test fun locateClass_findsInDex() {
        val match = SmaliDexRoundtrip.locateClass(listOf(dex), "Lcom/foo/Bar;")
        assertNotNull(match)
        assertEquals("classes.dex", match!!.dexFile.name)
        assertEquals("com/foo/Bar.smali", match.smaliRelativePath)
    }

    @Test fun locateClass_returnsNullForMissing() {
        assertEquals(null, SmaliDexRoundtrip.locateClass(listOf(dex), "Lcom/foo/Nope;"))
    }

    @Test fun listMethods_pagedAndSorted() {
        val (total, page) = SmaliDexRoundtrip.listMethods(dex, "Lcom/foo/Bar;", 10, 0)
        assertEquals(2, total)
        assertTrue(page.any { it.name == "onButtonClick" && it.signature == "(Landroid/view/View;)V" })
        assertEquals(1, SmaliDexRoundtrip.listMethods(dex, "Lcom/foo/Bar;", 1, 0).second.size)
        assertEquals(1, SmaliDexRoundtrip.listMethods(dex, "Lcom/foo/Bar;", 1, 1).second.size)
    }

    @Test fun disassembleAndAssemble_roundtripProducesValidDex() {
        val disDir = File(tmp.root, "dis")
        SmaliDexRoundtrip.disassemble(dex, disDir, 28)
        val smaliFile = File(disDir, "com/foo/Bar.smali")
        assertTrue(smaliFile.exists())
        val smali = smaliFile.readText()
        assertTrue(smali.contains(".method public onButtonClick"))

        // 修改 onButtonClick 中唯一的 const 指令后重新汇编
        // 该夹具中 const/4 v0, 1 唯一；String.replace 第三参是 ignoreCase（无 count 重载）。
        val modified = smali.replace("const/4 v0, 1", "nop\n    const/4 v0, 1", false)
        smaliFile.writeText(modified)
        val out = File(tmp.root, "new.dex")
        SmaliDexRoundtrip.assemble(SmaliDexRoundtrip.collectSmaliFiles(disDir), out, 28)
        SmaliDexRoundtrip.verifyDex(out)
        assertTrue(out.length() > 0)

        // 目标方法指令确实增加
        val loaded = org.jf.dexlib2.DexFileFactory.loadDexFile(out, org.jf.dexlib2.Opcodes.forApi(28))
        val cls = loaded.classes.first { it.type == "Lcom/foo/Bar;" }
        val method = cls.methods.first { it.name == "onButtonClick" }
        val opcodes = method.implementation!!.instructions.map { it.opcode.name }
        assertTrue("指令应包含 nop：$opcodes", opcodes.any { it.contains("NOP") })
    }

    @Test fun assemble_badSyntax_classifiedAsBadSmali() {
        // 直接汇编非法 smali 源文件，分类为 BAD_SMALI / ASSEMBLE_FAILED。
        val srcDir = File(tmp.root, "badsrc").apply { mkdirs() }
        val f = File(srcDir, "Broken.smali")
        f.writeText(SmaliTestFixtures.BAD_SMALI)
        val ex = runCatching {
            SmaliDexRoundtrip.assemble(listOf(f), File(tmp.root, "bad-out.dex"), 28)
        }.exceptionOrNull()
        assertTrue(ex is SmaliPatchException)
        assertTrue(
            "应归类为 BAD_SMALI 或 ASSEMBLE_FAILED，实际 ${(ex as SmaliPatchException).code}",
            ex.code == SmaliErrorCode.BAD_SMALI || ex.code == SmaliErrorCode.ASSEMBLE_FAILED
        )
    }

    @Test fun verifyDex_detectsCorruptChecksum() {
        val bytes = dex.readBytes()
        bytes[10] = (bytes[10].toInt() xor 0xFF).toByte()
        val corrupt = File(tmp.root, "corrupt.dex")
        corrupt.writeBytes(bytes)
        val ex = runCatching { SmaliDexRoundtrip.verifyDex(corrupt) }.exceptionOrNull()
        assertEquals(SmaliErrorCode.DEX_VERIFY_FAILED, (ex as SmaliPatchException).code)
    }

    private fun assertNotNull(x: Any?) = assertTrue(x != null)
}
