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

        // 从实际反汇编文本提取 const 指令（baksmali 可能把立即数渲染成 0x1），
        // 在其前插入一条使用空闲寄存器 v1 的真实指令；不依赖裸 nop 是否被保留。
        val constLine = SmaliTestFixtures.firstInstructionLine(smali, "const/4")
        val modified = smali.replace(
            constLine,
            "const/4 v1, 0\n    $constLine",
            false
        )
        smaliFile.writeText(modified)
        val out = File(tmp.root, "new.dex")
        SmaliDexRoundtrip.assemble(SmaliDexRoundtrip.collectSmaliFiles(disDir), out, 28)
        SmaliDexRoundtrip.verifyDex(out)
        assertTrue(out.length() > 0)

        // 目标方法指令确实由 2 条增加为 3 条，且含两条 const
        val loaded = org.jf.dexlib2.DexFileFactory.loadDexFile(out, org.jf.dexlib2.Opcodes.forApi(28))
        val cls = loaded.classes.first { it.type == "Lcom/foo/Bar;" }
        val method = cls.methods.first { it.name == "onButtonClick" }
        val instructions = method.implementation!!.instructions.toList()
        val opcodes = instructions.map { it.opcode.name }
        assertEquals(3, instructions.size)
        assertEquals(
            "应含两条 const 指令：$opcodes",
            2,
            opcodes.count { it.uppercase().contains("CONST") }
        )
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
