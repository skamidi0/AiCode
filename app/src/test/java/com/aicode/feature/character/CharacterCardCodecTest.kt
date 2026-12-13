package com.aicode.feature.character

import com.aicode.feature.character.domain.CharacterCard
import com.aicode.feature.character.domain.CharacterCardCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色卡解析的回归测试。
 *
 * 上游若更换角色卡导出格式，先跑这组用例：`./gradlew :app:testArmsoloDebugUnitTest --tests "*CharacterCardCodecTest*"`。
 */
class CharacterCardCodecTest {

    // ---------- JSON：酒馆 v2 ----------

    @Test
    fun v2_json_maps_all_fields() {
        val card = CharacterCardCodec.parseJson(
            """
            {"spec":"chara_card_v2","spec_version":"2.0","data":{
              "name":"小豆","description":"描述","personality":"温柔",
              "scenario":"咖啡馆","first_mes":"你好","mes_example":"<START>",
              "creator_notes":"备注"
            }}
            """.trimIndent()
        )
        assertNotNull(card)
        assertEquals("小豆", card!!.name)
        assertEquals("描述", card.description)
        assertEquals("温柔", card.personality)
        assertEquals("咖啡馆", card.scenario)
        assertEquals("你好", card.firstMessage)
        assertEquals("备注", card.creatorNotes)
    }

    @Test
    fun v2_json_maps_system_prompt_to_identity() {
        val card = CharacterCardCodec.parseJson(
            """
            {"spec":"chara_card_v2","spec_version":"2.0","data":{
              "name":"系统角色","system_prompt":"始终以茶馆老板身份回应"
            }}
            """.trimIndent()
        )
        assertNotNull(card)
        assertEquals("始终以茶馆老板身份回应", card!!.identityPrompt)
    }

    // ---------- JSON：第三方别名 ----------

    @Test
    fun json_avatar_data_url_round_trips() {
        val avatar = "data:image/png;base64,QUJD"
        val exported = CharacterCardCodec.toJson(
            CharacterCard(id = "card_test", name = "头像卡", avatarUri = avatar)
        )
        val parsed = CharacterCardCodec.parseJson(exported)
        assertNotNull(parsed)
        assertEquals(avatar, parsed!!.avatarUri)
    }

    @Test
    fun third_party_alias_keys_are_recognized() {
        val card = CharacterCardCodec.parseJson(
            """
            {"char_name":"A渗透工具词条","char_persona":"人设正文",
             "char_personality":"冷静","world_scenario":"内网环境",
             "char_greeting":"开始吧","example_dialogue":"示例","creatorcomment":"来源"}
            """.trimIndent()
        )
        assertNotNull(card)
        assertEquals("A渗透工具词条", card!!.name)
        assertEquals("人设正文", card.description)
        assertEquals("冷静", card.personality)
        assertEquals("内网环境", card.scenario)
        assertEquals("开始吧", card.firstMessage)
        assertEquals("示例", card.exampleDialogue)
        assertEquals("来源", card.creatorNotes)
    }

    @Test
    fun json_without_name_returns_null() {
        assertNull(CharacterCardCodec.parseJson("""{"description":"只有描述"}"""))
    }

    // ---------- Markdown ----------

    @Test
    fun markdown_with_heading_keeps_body() {
        val card = CharacterCardCodec.parseMarkdown(
            """
            # 小豆

            ## 人设
            这是一个很长的正文，用来验证 Markdown 卡能被正确解析。
            """.trimIndent(),
            fallbackName = "未命名"
        )
        assertNotNull(card)
        assertEquals("小豆", card!!.name)
        assertTrue(card.description.contains("很长的正文"))
    }

    @Test
    fun markdown_empty_body_falls_back_to_raw_text() {
        val raw = "只有一行没有标题的纯文本角色描述"
        val card = CharacterCardCodec.parseMarkdown(raw, fallbackName = "文本卡")
        assertNotNull(card)
        // 正文不能为空：被标题裁空时必须回退整份文件
        assertTrue(card!!.description.isNotBlank())
        assertTrue(card.description.contains("纯文本角色描述"))
    }

    // ---------- PNG ----------

    @Test
    fun png_with_chara_text_chunk_is_parsed() {
        val payload = java.util.Base64.getEncoder().encodeToString(
            """{"name":"PNG角色","description":"来自图片"}""".toByteArray()
        )
        val bytes = fakePngWithTextChunk("chara", payload)
        val card = CharacterCardCodec.parsePng(bytes)
        assertNotNull(card)
        assertEquals("PNG角色", card!!.name)
    }

    /**
     * 造一个只含签名 + tEXt 块的最小 PNG：解析器只扫块头，不需要真实图像数据。
     * tEXt 结构：keyword\0text，块外是 length(4) + type(4) + data + crc(4)。
     */
    private fun fakePngWithTextChunk(keyword: String, text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val data = keyword.toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0) + text.toByteArray(Charsets.ISO_8859_1)
        out.write(intBytes(data.size))
        out.write("tEXt".toByteArray(Charsets.US_ASCII))
        out.write(data)
        out.write(intBytes(0)) // crc 占位，解析器不校验
        return out.toByteArray()
    }

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )
}
