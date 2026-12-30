package eu.kanade.tachiyomi.data.library.ai

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.LibraryAiRank
import tachiyomi.domain.manga.model.Manga

class LibrarySortProtocolTest {
    private val ids = setOf(1L, 2L, 3L)
    private val categories = listOf(SortCategory("Xianxia", listOf("Coiling Dragon")), SortCategory("LitRPG"))

    @Test
    fun `categories are matched to the user's own spelling`() {
        val task = CategorySortTask(categories, CategoryRules())
        task.parse(
            """{"novels":[{"id":1,"categories":[" xianxia "]},{"id":"2","categories":"LITRPG"}]}""",
            ids,
        ) shouldBe
            mapOf(1L to listOf("Xianxia"), 2L to listOf("LitRPG"))
    }

    @Test
    fun `made up categories, unknown novels and repeated ids are ignored`() {
        val task = CategorySortTask(categories, CategoryRules())
        val answer = """{"novels":[
            {"id":1,"categories":["Romance"]},{"id":9,"categories":["LitRPG"]},
            {"id":2,"categories":["LitRPG","Xianxia"]},{"id":2,"categories":["Xianxia"]},{"id":3,"categories":[]},{"categories":["LitRPG"]}
        ]}"""
        task.parse(answer, ids) shouldBe mapOf(2L to listOf("LitRPG"), 3L to emptyList())
        task.newCategories shouldBe emptyList()
    }

    @Test
    fun `new categories stop at the limit and are offered to later batches`() {
        val task = CategorySortTask(categories, CategoryRules(maxNewCategories = 1, maxPerNovel = 2))
        task.systemPrompt("") shouldContain "At most 1 new ones"
        task.parse(
            """[{"id":1,"categories":["Cozy","Xianxia"]},{"id":2,"categories":["Horror"]},{"id":3,"categories":["cozy"]}]""",
            ids,
        ) shouldBe mapOf(1L to listOf("Cozy", "Xianxia"), 3L to listOf("Cozy"))
        task.newCategories shouldContainExactly listOf("Cozy")
        val next = task.systemPrompt("")
        next shouldContain "- LitRPG\n- Cozy"
        next shouldContain "Use only the listed categories"
    }

    @Test
    fun `the prompt carries examples, instructions and guidelines`() {
        val prompt = CategorySortTask(categories, CategoryRules(instructions = "Games go to LitRPG"))
            .systemPrompt("Be strict")
        prompt shouldContain "[Categories]\n- Xianxia (for example: Coiling Dragon)\n- LitRPG"
        prompt shouldContain "[Instructions of the user]\nGames go to LitRPG"
        prompt shouldContain "[Guidelines]\nBe strict"
        CategorySortTask(categories, CategoryRules()).systemPrompt("") shouldNotContain "[Guidelines]"
    }

    @Test
    fun `scores are kept between 0 and 100`() {
        RankSortTask("dark", "English").parse(
            """{"novels":[{"id":1,"score":140,"reason":" Grim "},{"id":2,"score":"61.6"},{"id":3,"score":"high"}]}""",
            ids,
        ) shouldBe mapOf(1L to LibraryAiRank(100, "Grim"), 2L to LibraryAiRank(62, ""))
    }

    @Test
    fun `a mood list is binding, and without one the moods in use are offered`() {
        val fixed = MoodSortTask(listOf("Cozy", "Dark"))
        fixed.parse("""{"novels":[{"id":1,"moods":["dark","Bleak"]},{"id":2,"moods":["Bleak"]}]}""", ids) shouldBe
            mapOf(1L to listOf("Dark"))

        val open = MoodSortTask(emptyList(), inUse = listOf("Cozy"))
        open.systemPrompt("") shouldContain "[Moods]\nCozy"
        open.parse(
            """{"novels":[{"id":1,"moods":["cozy","Bleak","A","B"]},{"id":2,"moods":["bleak","a, b"]}]}""",
            ids,
        ) shouldBe
            mapOf(1L to listOf("Cozy", "Bleak", "A"), 2L to listOf("Bleak"))
    }

    @Test
    fun `text around the JSON is skipped, and an answer without any is an error`() {
        val task = MoodSortTask(listOf("Cozy"))
        task.parse("Sure!\n```json\n{\"novels\":[{\"id\":1,\"moods\":[\"Cozy\"]}]}\n```", ids) shouldBe
            mapOf(1L to listOf("Cozy"))
        listOf("", "I can't do that", "{\"novels\":[{\"id\":1,", "{\"error\":1}").forEach { answer ->
            shouldThrow<InvalidSortAnswerException> { task.parse(answer, ids) }
        }
        task.parse("""{"novels":[]}""", ids).shouldBeEmpty()
    }

    @Test
    fun `only id, title, genres and a short description are sent`() {
        val input = sortInput(
            listOf(
                Manga.create().copy(
                    id = 1,
                    title = "A \"B\"",
                    genre = listOf("Action"),
                    description = "word\n\n ".repeat(200),
                    notes = "private",
                    url = "/secret",
                ),
            ),
        )
        val novel = Json.parseToJsonElement(
            input.substringAfter('\n'),
        ).jsonObject.getValue("novels").jsonArray.single().jsonObject
        novel.keys shouldContainExactly setOf("id", "title", "genres", "description")
        val description = novel.getValue("description").jsonPrimitive.content
        (description.length <= 401) shouldBe true
        description.endsWith("word…") shouldBe true
    }

    @Test
    fun `every field of the answer format is required, as strict mode wants`() {
        val schema = RankSortTask("dark", "English").outputFormat.schema
        val item = schema.getValue("properties").jsonObject.getValue("novels").jsonObject.getValue("items").jsonObject
        item.getValue("required").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("id", "score", "reason")
        item.getValue("properties").jsonObject.keys shouldContainExactly setOf("id", "score", "reason")
        item.getValue("additionalProperties").jsonPrimitive.content shouldBe "false"
    }

    @Test
    fun `the answer format names the categories unless new ones are allowed`() {
        fun list(task: LibrarySortTask<*>, field: String) = task.outputFormat.schema.getValue("properties")
            .jsonObject.getValue("novels").jsonObject.getValue("items").jsonObject.getValue("properties")
            .jsonObject.getValue(field).jsonObject
        fun allowed(task: LibrarySortTask<*>, field: String) = list(task, field).getValue("items")
            .jsonObject["enum"]?.jsonArray?.map { it.jsonPrimitive.content }
        fun limit(task: LibrarySortTask<*>, field: String) =
            list(task, field).getValue("maxItems").jsonPrimitive.content

        limit(CategorySortTask(categories, CategoryRules(maxPerNovel = 2)), "categories") shouldBe "2"
        limit(MoodSortTask(listOf("Dark")), "moods") shouldBe "3"

        allowed(CategorySortTask(categories, CategoryRules()), "categories") shouldBe listOf("Xianxia", "LitRPG")
        val open = CategorySortTask(categories, CategoryRules(maxNewCategories = 1))
        allowed(open, "categories") shouldBe null
        open.parse("""{"novels":[{"id":1,"categories":["Cozy"]}]}""", ids)
        allowed(open, "categories") shouldBe listOf("Xianxia", "LitRPG", "Cozy")
        allowed(MoodSortTask(listOf("Dark")), "moods") shouldBe listOf("Dark")
        allowed(MoodSortTask(emptyList(), inUse = listOf("Dark")), "moods") shouldBe null
    }
}
