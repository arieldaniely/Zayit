package io.github.kdroidfilter.seforimapp.framework.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalLibraryQueryRouterTest {
    @Test
    fun `personal outgoing links look up mixed targets without union scans`() {
        val sql =
            "SELECT l.id, b.title, tl.content FROM link l " +
                "JOIN book b ON b.id = l.targetBookId JOIN line tl ON tl.id = l.targetLineId " +
                "WHERE l.sourceLineId IN (?) ORDER BY l.id"
        val routed = PersonalLibraryQueryRouter.route(sql, mapOf(0 to -10L), attached = true)
        PersistentSqliteDriver("jdbc:sqlite::memory:").use { driver ->
            val connection = driver.getConnection()
            connection.createStatement().use { statement ->
                statement.execute("ATTACH DATABASE ':memory:' AS personal")
                for (schema in listOf("main", "personal")) {
                    statement.execute("CREATE TABLE $schema.book(id INTEGER PRIMARY KEY, title TEXT)")
                    statement.execute("CREATE TABLE $schema.line(id INTEGER PRIMARY KEY, content TEXT)")
                }
                statement.execute(
                    "CREATE TABLE personal.link(id INTEGER PRIMARY KEY, sourceLineId INTEGER, " +
                        "targetBookId INTEGER, targetLineId INTEGER)",
                )
                statement.execute("CREATE INDEX personal.link_source ON link(sourceLineId)")
                statement.execute("INSERT INTO main.book VALUES (1, 'Base')")
                statement.execute("INSERT INTO main.line VALUES (2, 'Base text')")
                statement.execute("INSERT INTO personal.book VALUES (-1, 'Personal')")
                statement.execute("INSERT INTO personal.line VALUES (-2, 'Personal text')")
                statement.execute("INSERT INTO personal.link VALUES (-2,-10,1,2),(-1,-10,-1,-2),(0,-10,1,99)")
            }
            connection.prepareStatement(routed).use { statement ->
                statement.setLong(1, -10)
                statement.executeQuery().use { rows ->
                    val targets = buildList { while (rows.next()) add(rows.getString(2) to rows.getString(3)) }
                    assertEquals(listOf("Base" to "Base text", "Personal" to "Personal text"), targets)
                }
            }
            connection.prepareStatement("EXPLAIN QUERY PLAN $routed").use { statement ->
                statement.setLong(1, -10)
                statement.executeQuery().use { rows ->
                    val plan = buildList { while (rows.next()) add(rows.getString(4)) }
                    for (alias in listOf("b_main", "b_personal", "tl_main", "tl_personal")) {
                        assertTrue(plan.any { "SEARCH $alias USING INTEGER PRIMARY KEY" in it }, plan.toString())
                    }
                    assertFalse(plan.any { "UNION ALL" in it }, plan.toString())
                }
            }
        }
    }

    @Test
    fun `merges imported commentaries only for base sources with additional links`() {
        val sql =
            "SELECT l.id, b.title, tl.content FROM link l " +
                "JOIN connection_type ct ON ct.id = l.connectionTypeId " +
                "JOIN book b ON b.id = l.targetBookId JOIN line tl ON tl.id = l.targetLineId " +
                "WHERE l.sourceLineId IN (?)"
        val routed =
            PersonalLibraryQueryRouter.route(
                sql,
                mapOf(0 to 12L),
                attached = true,
                additionalSourceBookIds = setOf(1L),
                additionalSourceLineIds = setOf(12L),
            )
        assertTrue("FROM link l" in routed)
        assertTrue("JOIN main.\"connection_type\" ct" in routed)
        assertTrue("JOIN book b" in routed)
        assertTrue("JOIN line tl" in routed)
        val unrelated =
            PersonalLibraryQueryRouter.route(
                sql,
                mapOf(0 to 13L),
                attached = true,
                additionalSourceBookIds = setOf(1L),
                additionalSourceLineIds = setOf(12L),
            )
        assertTrue("FROM main.\"link\" l" in unrelated)
    }

    @Test
    fun `looks up both libraries by primary key for inverse personal links`() {
        val sql =
            "SELECT l.id, b.title, sl.content FROM link l " +
                "JOIN connection_type ct ON ct.id = l.connectionTypeId " +
                "JOIN book b ON b.id = l.sourceBookId JOIN line sl ON sl.id = l.sourceLineId " +
                "WHERE l.targetLineId IN (?) ORDER BY b.orderIndex, sl.lineIndex"
        val routed = PersonalLibraryQueryRouter.routeLinkQueryToSchema(sql, "personal", allowBaseSources = true)
        PersistentSqliteDriver("jdbc:sqlite::memory:").use { driver ->
            val connection = driver.getConnection()
            connection.createStatement().use { statement ->
                statement.execute("ATTACH DATABASE ':memory:' AS personal")
                for (schema in listOf("main", "personal")) {
                    statement.execute("CREATE TABLE $schema.book(id INTEGER PRIMARY KEY, title TEXT, orderIndex INTEGER)")
                    statement.execute("CREATE TABLE $schema.line(id INTEGER PRIMARY KEY, content TEXT, lineIndex INTEGER)")
                }
                statement.execute("CREATE TABLE main.connection_type(id INTEGER PRIMARY KEY)")
                statement.execute("INSERT INTO main.connection_type VALUES (1)")
                statement.execute(
                    "CREATE TABLE personal.link(id INTEGER PRIMARY KEY, sourceBookId INTEGER, sourceLineId INTEGER, " +
                        "targetLineId INTEGER, connectionTypeId INTEGER)",
                )
                statement.execute("CREATE INDEX personal.link_target ON link(targetLineId)")
                statement.execute("INSERT INTO main.book VALUES (1, 'Base book', 2)")
                statement.execute("INSERT INTO main.line VALUES (2, 'Base source', 0)")
                statement.execute("INSERT INTO personal.book VALUES (-1, 'Personal book', 1)")
                statement.execute("INSERT INTO personal.line VALUES (-2, 'Personal source', 0)")
                statement.execute("INSERT INTO personal.link VALUES (-1, 1, 2, -10, 1), (-2, -1, -2, -10, 1), (-3, 1, 99, -10, 1)")
                for (table in listOf("book", "line")) {
                    statement.execute("CREATE TEMP VIEW $table AS SELECT * FROM main.$table UNION ALL SELECT * FROM personal.$table")
                }
            }

            connection.prepareStatement(routed).use { statement ->
                statement.setLong(1, -10)
                statement.executeQuery().use { rows ->
                    val sources = buildList { while (rows.next()) add(rows.getString(2) to rows.getString(3)) }
                    assertEquals(listOf("Personal book" to "Personal source", "Base book" to "Base source"), sources)
                }
            }
            connection.prepareStatement("EXPLAIN QUERY PLAN $routed").use { statement ->
                statement.setLong(1, -10)
                statement.executeQuery().use { rows ->
                    val plan = buildList { while (rows.next()) add(rows.getString(4)) }
                    for (alias in listOf("b_main", "b_personal", "sl_main", "sl_personal")) {
                        assertTrue(plan.any { "SEARCH $alias USING INTEGER PRIMARY KEY" in it }, plan.toString())
                    }
                    assertFalse(plan.any { "UNION ALL" in it }, plan.toString())
                }
            }
        }
    }

    @Test
    fun `first binding capture does not traverse a large binder`() {
        var trailingBindingsVisited = 0

        val first =
            captureFirstBinding {
                bindLong(0, -42L)
                repeat(10_000) { index ->
                    trailingBindingsVisited++
                    bindLong(index + 1, index.toLong())
                }
            }

        assertEquals(-42L, first)
        assertEquals(0, trailingBindingsVisited)
    }

    @Test
    fun `routes base and personal entity queries directly`() {
        val sql = "SELECT charCount FROM line WHERE bookId = ? ORDER BY lineIndex"
        val base = PersonalLibraryQueryRouter.route(sql, 42L, attached = true)
        val personal = PersonalLibraryQueryRouter.route(sql, -42L, attached = true)
        assertTrue("FROM main.\"line\"" in base)
        assertTrue("FROM personal.\"line\"" in personal)
    }

    @Test
    fun `routes every table in toc joins to the same partition`() {
        val sql =
            "SELECT t.*, tt.text FROM tocEntry t JOIN tocText tt ON t.textId = tt.id " +
                "WHERE t.bookId = ?"
        val routed = PersonalLibraryQueryRouter.route(sql, -7L, attached = true)
        assertTrue("FROM personal.\"tocEntry\" t" in routed)
        assertTrue("JOIN personal.\"tocText\" tt" in routed)
    }

    @Test
    fun `keeps merged searches and inverse cross-library discovery on union views`() {
        val titleSearch = "SELECT * FROM book WHERE title LIKE ? ORDER BY title LIMIT ?"
        val links = "SELECT l.* FROM link l JOIN line sl ON l.sourceLineId = sl.id WHERE l.targetLineId IN (?)"
        assertEquals(titleSearch, PersonalLibraryQueryRouter.route(titleSearch, "%test%", attached = true))
        assertEquals(links, PersonalLibraryQueryRouter.route(links, -11L, attached = true))
    }

    @Test
    fun `routes base commentary joins directly`() {
        val sql =
            "SELECT l.*, ct.name, b.title, tl.content FROM link l " +
                "JOIN connection_type ct ON l.connectionTypeId = ct.id " +
                "JOIN book b ON l.targetBookId = b.id JOIN line tl ON l.targetLineId = tl.id " +
                "WHERE l.sourceLineId IN (?) AND l.targetBookId IN (?)"
        val routed = PersonalLibraryQueryRouter.route(sql, mapOf(0 to 12L, 1 to 34L), attached = true)
        assertTrue("FROM main.\"link\" l" in routed)
        assertTrue("JOIN main.\"connection_type\" ct" in routed)
        assertTrue("JOIN main.\"book\" b" in routed)
        assertTrue("JOIN main.\"line\" tl" in routed)
    }

    @Test
    fun `routes personal link with base commentary target across schemas`() {
        val sql =
            "SELECT l.*, ct.name, b.title, tl.content FROM link l " +
                "JOIN connection_type ct ON l.connectionTypeId = ct.id " +
                "JOIN book b ON l.targetBookId = b.id JOIN line tl ON l.targetLineId = tl.id " +
                "WHERE l.sourceLineId IN (?, ?) AND l.targetBookId IN (?)"
        val routed =
            PersonalLibraryQueryRouter.route(
                sql,
                mapOf(0 to -12L, 1 to -13L, 2 to 34L),
                attached = true,
            )
        assertTrue("FROM personal.\"link\" l" in routed)
        assertTrue("JOIN main.\"connection_type\" ct" in routed)
        assertTrue("JOIN main.\"book\" b" in routed)
        assertTrue("JOIN main.\"line\" tl" in routed)
    }

    @Test
    fun `routes inverse navigation by personal source book`() {
        val sql =
            "SELECT l.sourceLineId FROM link l " +
                "WHERE l.targetLineId IN (?, ?) AND l.sourceBookId = ? LIMIT 1"
        val routed =
            PersonalLibraryQueryRouter.route(
                sql,
                mapOf(0 to 10L, 1 to 11L, 2 to -42L),
                attached = true,
            )
        assertTrue("FROM personal.\"link\" l" in routed)
    }

    @Test
    fun `personal target forces personal link storage even for a base source`() {
        val sql =
            "SELECT l.targetLineId FROM link l " +
                "WHERE l.sourceLineId IN (?) AND l.targetBookId = ? LIMIT 1"
        val routed =
            PersonalLibraryQueryRouter.route(
                sql,
                mapOf(0 to 10L, 1 to -42L),
                attached = true,
            )
        assertTrue("FROM personal.\"link\" l" in routed)
    }

    @Test
    fun `does not route while overlay is detached`() {
        val sql = "SELECT * FROM line WHERE id = ?"
        assertEquals(sql, PersonalLibraryQueryRouter.route(sql, -1L, attached = false))
    }

    @Test
    fun `routes inverse link joins to each forced physical partition`() {
        val sql =
            "SELECT l.id, b.title, sl.content FROM link l " +
                "JOIN connection_type ct ON l.connectionTypeId = ct.id " +
                "JOIN line sl ON sl.id = l.sourceLineId " +
                "JOIN book b ON l.sourceBookId = b.id WHERE l.targetLineId IN (?)"

        val main = PersonalLibraryQueryRouter.routeLinkQueryToSchema(sql, "main")
        assertTrue("FROM main.\"link\" l" in main)
        assertTrue("JOIN main.\"connection_type\" ct" in main)
        assertTrue("JOIN main.\"line\" sl" in main)
        assertTrue("JOIN main.\"book\" b" in main)

        val personal = PersonalLibraryQueryRouter.routeLinkQueryToSchema(sql, "personal")
        assertTrue("FROM personal.\"link\" l" in personal)
        assertTrue("JOIN main.\"connection_type\" ct" in personal)
        assertTrue("JOIN personal.\"line\" sl" in personal)
        assertTrue("JOIN personal.\"book\" b" in personal)
    }

    @Test
    fun `routes unaliased link counts to a forced partition`() {
        val sql = "SELECT COUNT(*) FROM link WHERE targetBookId = ?"

        val routed = PersonalLibraryQueryRouter.routeLinkQueryToSchema(sql, "personal")

        assertTrue("FROM personal.\"link\"" in routed)
    }

    @Test
    fun `inverse partition index skips unrelated personal links`() {
        val driver = PersistentSqliteDriver("jdbc:sqlite::memory:")
        try {
            driver.getConnection().createStatement().use { statement ->
                statement.execute("ATTACH DATABASE ':memory:' AS personal")
                statement.execute("CREATE TABLE personal.link(targetLineId INTEGER NOT NULL)")
                statement.execute("CREATE INDEX personal.idx_personal_target_line ON link(targetLineId)")
                statement.execute("INSERT INTO personal.link(targetLineId) VALUES(70)")
            }
            driver.setPersonalOverlayAttached(
                attached = true,
                targetBookIds = setOf(7L),
                sourceTargetBookIds = setOf(7L),
                mentionBookIds = setOf(9L),
            )

            assertEquals(
                listOf("hit"),
                driver.queryEachLinkPartitionForTargetLines(listOf(60L)) { "hit" },
            )
            assertEquals(
                listOf("hit", "hit"),
                driver.queryEachLinkPartitionForTargetLines(listOf(70L)) { "hit" },
            )
            assertEquals(
                listOf("hit"),
                driver.queryEachLinkPartitionForTargetLines(listOf(-80L)) { "hit" },
            )
            assertTrue(driver.hasAdditionalLinksTargetingBook(7L))
            assertTrue(!driver.hasAdditionalLinksTargetingBook(8L))
            assertTrue(driver.hasAdditionalSourceLinksTargetingBook(7L))
            assertTrue(!driver.hasAdditionalSourceLinksTargetingBook(9L))
            assertTrue(driver.hasAdditionalMentionLinksForBook(9L))
        } finally {
            driver.close()
        }
    }
}
