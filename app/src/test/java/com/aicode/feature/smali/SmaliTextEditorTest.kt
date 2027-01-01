package com.aicode.feature.smali

import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.SmaliTextEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmaliTextEditorTest {

    private val sample = """
        .class public Lcom/foo/Bar;
        .super Ljava/lang/Object;

        .method public onButtonClick(Landroid/view/View;)V
            .registers 2
            return-void
        .end method

        .method public onButtonClick()V
            .registers 1
            return-void
        .end method
    """.trimIndent()

    @Test
    fun countOccurrences_literalNonOverlapping() {
        assertEquals(2, SmaliTextEditor.countOccurrences(sample, "return-void"))
        assertEquals(0, SmaliTextEditor.countOccurrences(sample, "nope"))
    }

    @Test
    fun replaceUnique_success() {
        val out = SmaliTextEditor.replaceUnique(sample, ".registers 2", ".registers 3", "Lcom/foo/Bar;")
        assertTrue(out.contains(".registers 3"))
        assertTrue(out.contains(".registers 1"))
    }

    @Test
    fun replaceUnique_noMatch() {
        val ex = runCatching {
            SmaliTextEditor.replaceUnique(sample, "does-not-exist", "x", "Lcom/foo/Bar;")
        }.exceptionOrNull()
        assertTrue(ex is SmaliPatchException)
        assertEquals(SmaliErrorCode.NO_MATCH, (ex as SmaliPatchException).code)
        assertEquals("0", ex.details["matchCount"])
    }

    @Test
    fun replaceUnique_ambiguous() {
        val ex = runCatching {
            SmaliTextEditor.replaceUnique(sample, "return-void", "nop", "Lcom/foo/Bar;")
        }.exceptionOrNull()
        assertTrue(ex is SmaliPatchException)
        assertEquals(SmaliErrorCode.AMBIGUOUS_MATCH, (ex as SmaliPatchException).code)
        assertEquals("2", ex.details["matchCount"])
    }

    @Test
    fun replaceMethod_byNameAndSignature() {
        val (out, block) = SmaliTextEditor.replaceMethod(
            sample, "onButtonClick", "(Landroid/view/View;)V",
            "nop\nreturn-void", "Lcom/foo/Bar;"
        )
        assertEquals("(Landroid/view/View;)V", block.signature)
        // 第一个方法体被替换，第二个重载保留
        assertTrue(out.contains("nop"))
        assertEquals(2, SmaliTextEditor.parseMethodBlocks(out).size)
    }

    @Test
    fun replaceMethod_wrongSignature() {
        val ex = runCatching {
            SmaliTextEditor.replaceMethod(
                sample, "onButtonClick", "(I)V", "return-void", "Lcom/foo/Bar;"
            )
        }.exceptionOrNull()
        assertEquals(SmaliErrorCode.METHOD_NOT_FOUND, (ex as SmaliPatchException).code)
        assertTrue(ex.message!!.contains("(I)V"))
    }

    @Test
    fun replaceMethod_ambiguousOverloadWithoutSignature() {
        val ex = runCatching {
            SmaliTextEditor.replaceMethod(sample, "onButtonClick", null, "return-void", "Lcom/foo/Bar;")
        }.exceptionOrNull()
        assertEquals(SmaliErrorCode.AMBIGUOUS_METHOD, (ex as SmaliPatchException).code)
        assertTrue(ex.message!!.contains("重载"))
    }

    @Test
    fun replaceMethod_notFound() {
        val ex = runCatching {
            SmaliTextEditor.replaceMethod(sample, "missing", null, "return-void", "Lcom/foo/Bar;")
        }.exceptionOrNull()
        assertEquals(SmaliErrorCode.METHOD_NOT_FOUND, (ex as SmaliPatchException).code)
    }

    @Test
    fun buildReplacement_wrapsBodyWithOriginalHeader() {
        val out = SmaliTextEditor.buildReplacement(
            ".method public foo()V",
            "    nop\n    return-void"
        )
        assertTrue(out.startsWith(".method public foo()V"))
        assertTrue(out.trimEnd().endsWith(".end method"))
        assertTrue(out.contains("nop"))
    }

    @Test
    fun buildReplacement_fullMethodRequiresEnd() {
        val ex = runCatching {
            SmaliTextEditor.buildReplacement(".method foo()V", ".method public foo()V\nnop")
        }.exceptionOrNull()
        assertEquals(SmaliErrorCode.BAD_SMALI, (ex as SmaliPatchException).code)
    }

    @Test
    fun normalizeSignature_rejectsIncomplete() {
        val ex = runCatching { SmaliTextEditor.normalizeSignature("V") }.exceptionOrNull()
        assertEquals(SmaliErrorCode.BAD_ARGS, (ex as SmaliPatchException).code)
    }

    @Test
    fun parseHeader_objectReturnType() {
        val (name, sig) = SmaliTextEditor.parseHeader(
            ".method public handle(Landroid/content/Intent;)Landroid/os/Bundle;"
        )
        assertEquals("handle", name)
        assertEquals("(Landroid/content/Intent;)Landroid/os/Bundle;", sig)
    }
}
