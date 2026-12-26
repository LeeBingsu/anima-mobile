package app.anima.phone

import app.anima.phone.wildcard.ExpandError
import app.anima.phone.wildcard.FileSlot
import app.anima.phone.wildcard.Template
import app.anima.phone.wildcard.WildcardFiles
import app.anima.phone.wildcard.WildcardFolder
import app.anima.phone.wildcard.escape
import app.anima.phone.wildcard.escapeDynamic
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 원본 파이썬 패키지와 견주는 자료는 test/resources/dynamic/make.py가 만든다 */
@RunWith(RobolectricTestRunner::class)
class DynamicPromptsTest {
    @get:Rule val temp = TemporaryFolder()
    private val lists = mapOf("color" to listOf("red", "green", "blue"), "nested" to listOf("a {x|y}", "b"))
    private val files = WildcardFiles { lists[it].orEmpty() }

    private fun expand(text: String, seed: Long = 1, turn: Long = 0) = Template(text).expand(seed, files = files, turn = turn)
    private fun all(text: String, times: Int = 400) = (0L until times).map { expand(text, it) }.toSet()
    private fun error(text: String) = assertThrows(ExpandError::class.java) { expand(text) }.code

    @Test fun `원본 패키지와 나올 수 있는 글이 같다`() {
        val data = JSONObject(File("src/test/resources/dynamic/cases.json").readText())
        val folder = WildcardFolder(temp.newFolder())
        data.getJSONObject("files").run { keys().forEach { folder.write(it, getString(it)) } }
        val cases = data.getJSONArray("cases")
        assertTrue(cases.length() >= 45)
        fun plain(s: String) = s.replace(Regex("[\\s,]+"), " ").trim()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val want = c.getJSONArray("out").run { List(length()) { plain(getString(it)) } }.toSet()
            val t = Template(c.getString("text"))
            val got = (0L until 60L * want.size + 40).map { plain(t.expand(it, files = folder, turn = it)) }.toSet()
            assertEquals(c.getString("text"), want, got)
        }
    }

    @Test fun `가중치와 개수`() {
        val counts = (0L until 4000).groupingBy { expand("{3::a|b|0::c}", it) }.eachCount()
        assertEquals(setOf("a", "b"), counts.keys)
        assertEquals(3.0, counts.getValue("a").toDouble() / counts.getValue("b"), 0.4)
        assertTrue(all("{2$$ and $\$a|b|c}").all { it.matches(Regex("([abc]) and (?!\\1)[abc]")) })
        assertEquals(setOf(1, 2, 3), all("{1-3$\$a|b|c}").map { it.split(", ").size }.toSet())
        assertEquals(setOf(2, 3), all("{2-$\$a|b|c}").map { it.split(", ").size }.toSet())
        assertEquals(setOf("a, a", "b, b"), all("\${x=!{a|b}}\${x}, \${x}"))
        assertEquals(4, all("\${x={a|b}}\${x}, \${x}").size)
        assertEquals(6, all("{2$\$__color__}").size)
    }

    @Test fun `차례대로와 모든 조합`() {
        assertEquals(listOf("a", "b", "c", "a"), (0L..3).map { expand("{@a|b|c}", it * 77, it) })
        assertEquals(6, (0L..5).map { expand("{!a|b} {!x|y|z}", 5, it) }.toSet().size)
        assertEquals(listOf("red", "green", "blue"), (0L..2).map { expand("__@color__", 5, it) })
        // 작가 앞의 @는 차례대로가 아니다
        assertEquals(setOf("@wlop", "@ask"), all("{@wlop|@ask}, {2$\$a|a}".substringBefore(",")))
        assertEquals(setOf("@wlop", "@ask"), (0L..40).map { expand("\${q=1}{@wlop|@ask}", it) }.toSet())
        assertEquals(listOf("@wlop", "@ask"), (0L..1).map { expand("{@@wlop|@ask}", 3, it) })
        assertEquals("a, b", expand("{@2$\$a|b}"))
        assertTrue(Template("{@a|b}").ordered)
        assertFalse(Template("{@a|@b}").ordered)
    }

    @Test fun `같은 시드면 같은 글`() {
        val text = "{2$\$a|b|c|d}, __color__, \${v={x|y|z}}\${v} __nested__"
        for (seed in 0L..50) assertEquals(expand(text, seed), expand(text, seed))
    }

    @Test fun `주석`() {
        assertEquals("a, b", expand("a, // 메모 {\n/* 여러\n줄 { */b").replace(Regex("\\s+"), " "))
        assertEquals("https://a.b/c", expand("https://a.b/c"))
        assertEquals(">///<, 1girl", expand(">///<, 1girl"))
        assertEquals("red", expand("{1$\$red} # 메모"))
        assertEquals("a # b", expand("a # b")) // 다른 문법이 없으면 와카아카와 같게 둔다
        assertEquals("a // b", expand("a \\// b"))
        assertEquals("a #1 b", expand("a #1 b{1$$}"))
        assertEquals("# a", expand("\\# {1$\$a}"))
    }

    @Test fun `못 펼치는 글은 까닭을 말한다`() {
        assertEquals("E_NO_FILE", error("__없음__"))
        assertEquals("E_VARIABLE", error("__color__ {a|\${x:\${y}}}\${y=1}".replace("{a|", "{")))
        assertEquals("E_VARIABLE_LOOP", error("\${x=a \${x}}\${x}"))
        assertEquals("E_UNCLOSED_CHOICE", error("{2$\$a|b"))
        assertTrue(Template.problem("{2$\$a|b")!!.contains("닫히지 않은"))
        assertNull(Template.problem("__없음__")) // 파일은 만들 때 찾는다
        assertTrue(Template.explain(ExpandError("E_NO_FILE", "없음")).startsWith("__없음__"))
    }

    @Test fun `와카아카의 이름과 섞어 쓴다`() {
        assertEquals(listOf("머리"), Template("\${x=a} \${x} \${머리} {2$\$a|b}").refs.map { it.name })
        assertEquals(emptyList<String>(), Template("\${x=a} \${x}").refs.map { it.name })
        assertEquals(listOf("abcdefghijkl"), Template("{2$\$\${w:abcdefghijkl}|b}").refs.map { it.id })
        assertFalse(Template("{a|{3*b|c}} \${머리} ^__^, @_@, a_b").isDynamic)
    }

    @Test fun `글자 그대로 적은 글은 다시 펼쳐지지 않는다`() {
        val pieces = listOf("\\", "{", "}", "$", "|", "#", "a", ",", "\n", " ", "/", "*", "_", "__", ":", "2$$", "//", "b__", "@", "%")
        val random = java.util.Random(7)
        repeat(20_000) {
            val s = List(random.nextInt(9)) { pieces[random.nextInt(pieces.size)] }.joinToString("")
            assertEquals(s, s.trim(), Template(escapeDynamic(escape(s))).expand(1))
        }
    }

    @Test fun `와일드카드 파일을 넣는다`() {
        val folder = WildcardFolder(temp.newFolder())
        val yaml = "clothes:\n  top:\n    - shirt # 메모\n    - \"red, dress\"\n    - 'it''s'\n  bottom: [skirt, \"a, b\"]\nhair:\n- long hair\n- {a|b} hair\n"
        assertEquals(3, folder.import("my.yaml", yaml.byteInputStream()))
        assertEquals(listOf("shirt", "red, dress", "it's"), folder.values("clothes/top"))
        assertEquals(listOf("skirt", "a, b"), folder.values("clothes/bottom"))
        assertEquals(listOf("long hair", "{a|b} hair"), folder.values("hair"))
        assertEquals(5, folder.values("clothes/*").size)
        assertEquals(7, folder.values("**").size)
        assertEquals(3, folder.values("top").size) // 폴더를 빼고 적어도 찾는다
        assertEquals(2, folder.import("a.json", """{"x":{"y":["1","2"]},"z":["3"],"n":5}""".byteInputStream()))
        assertEquals(listOf("1", "2"), folder.values("x/y"))
        folder.import("w.yaml", "무게:\n  - text: 가\n    weight: 3\n  - weight: 0\n    text: 나\n  - 다\n하나: 글\n".byteInputStream())
        assertEquals(listOf("3.0::가", "0.0::나", "다"), folder.values("무게"))
        assertEquals(listOf("글"), folder.values("하나"))
        folder.import("w.json", """{"제이슨":[{"text":"가","weight":2},"나"]}""".byteInputStream())
        assertEquals(listOf("2.0::가", "나"), folder.values("제이슨"))
        assertEquals(setOf("가", "다"), (0L..60).map { Template("__무게__").expand(it, files = folder) }.toSet())
        for (n in listOf("w", "무게", "하나", "제이슨")) folder.delete(n)
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                for ((name, text) in listOf("wildcards/눈/색.txt" to "# 메모\n\nred eyes\nblue eyes", "../../밖.txt" to "x", "그림.png" to "y")) {
                    z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry()
                }
            }
        }
        assertEquals(2, folder.import("모음.zip", zip.toByteArray().inputStream()))
        assertEquals(listOf("red eyes", "blue eyes"), folder.values("눈/색"))
        assertEquals(listOf("x"), folder.values("밖")) // 폴더 밖에는 쓰지 않는다
        assertThrows(IOException::class.java) { folder.import("a.txt", "\n# 메모만\n".byteInputStream()) }
        assertThrows(IOException::class.java) { folder.import("a.png", "x".byteInputStream()) }
        folder.delete("눈/색")
        assertFalse("눈/색" in folder.names())
    }

    @Test fun `파일 이름 자동완성 자리`() {
        fun slot(marked: String) = FileSlot.at(marked.replace("^", ""), marked.indexOf('^'))
        assertEquals("co", slot("a, __co^")!!.query)
        assertEquals("", slot("{a|__^}")!!.query)
        assertNull(slot("__color__^"))
        assertNull(slot("a_b^"))
        assertEquals("a __color__" to 11, FileSlot.put("a __co", slot("a __co^")!!, "color"))
        assertEquals("__color__, b" to 9, FileSlot.put("__col__, b", slot("__co^l__, b")!!, "color"))
        assertEquals("__@color__" to 10, FileSlot.put("__@c", slot("__@c^")!!, "color"))
    }
}
