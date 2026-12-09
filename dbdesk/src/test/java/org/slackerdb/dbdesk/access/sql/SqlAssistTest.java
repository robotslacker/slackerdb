package org.slackerdb.dbdesk.access.sql;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbdesk.access.sql.SqlAssist.Catalog;
import org.slackerdb.dbdesk.access.sql.SqlAssist.Catalog.Column;
import org.slackerdb.dbdesk.access.sql.SqlAssist.Catalog.Table;
import org.slackerdb.dbdesk.access.sql.SqlAssist.Completion;
import org.slackerdb.dbdesk.access.sql.SqlAssist.Suggestion;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 目录与 sql_auto_complete 的行仿照 docs/DBDESK-SPIKE-RESULTS.md S1 的实测。 */
class SqlAssistTest {

    private static final Catalog CATALOG = new Catalog(List.of(
            new Table("sales", "orders", "BASE TABLE", List.of(new Column("order_id", "INTEGER"),
                    new Column("customer_id", "INTEGER"), new Column("order_date", "DATE"),
                    new Column("amount", "DOUBLE"), new Column("status", "VARCHAR"))),
            new Table("sales", "customers", "BASE TABLE", List.of(new Column("customer_id", "INTEGER"),
                    new Column("customer_name", "VARCHAR"), new Column("region", "VARCHAR"))),
            new Table("main", "inventory", "BASE TABLE", List.of(new Column("item_id", "INTEGER"),
                    new Column("item_name", "VARCHAR"), new Column("qty", "INTEGER")))),
            Set.of("str_split", "str_split_regex", "sum", "strftime"),
            Set.of("select", "from", "where", "abort", "absolute", "order", "or"));

    private static List<String> labels(Completion completion) {
        return completion.options().stream().map(SqlAssist.Option::label).toList();
    }

    private static Completion at(String textWithCaret, List<Suggestion> extension) {
        int cursor = textWithCaret.indexOf('|');
        String text = textWithCaret.replace("|", "");
        return SqlAssist.complete(text, cursor, CATALOG, extension);
    }

    private static List<Suggestion> ext(String statementPrefix, String... suggestions) {
        return java.util.Arrays.stream(suggestions).map(Suggestion::new).toList();
    }

    @Test
    void contextFindsStatementPrefixQualifierAndAliases() {
        String sql = "select 1; select o.am from sales.orders o join sales.customers as c on o.customer_id = c.customer_id";
        int cursor = sql.indexOf("o.am") + 4;
        SqlContext ctx = SqlContext.at(sql, cursor);
        assertEquals("am", ctx.prefix());
        assertEquals("o", ctx.qualifier());
        assertEquals(" select o.am", ctx.statementPrefix());
        assertEquals(List.of(new SqlContext.TableUse("sales", "orders", "o"), new SqlContext.TableUse("sales", "customers", "c")),
                ctx.tables(), "aliases after the cursor count too");
        assertEquals("orders", ctx.resolve("o").name());

        SqlContext from = SqlContext.at("select * from a x, b y where ", 14);
        assertTrue(from.expectsTable());
        assertEquals(List.of(new SqlContext.TableUse(null, "a", "x"), new SqlContext.TableUse(null, "b", "y")),
                SqlContext.at("select * from a x, b y where x.", 31).tables());
        assertTrue(SqlContext.at("select 'abc", 9).inLiteral());
        assertTrue(SqlContext.at("select 1 -- note", 15).inLiteral());
        assertFalse(SqlContext.at("select 'a' as x", 15).inLiteral());
        assertEquals("sales.orders", SqlContext.at("select sales.orders.", 20).qualifier());
        assertEquals("My Table", SqlContext.at("select \"My Table\".", 18).qualifier());
        assertNull(SqlContext.at("select * from read_csv('x') r where ", 36).resolve("read_csv"));
    }

    @Test
    void aliasAndSchemaContextsUseTheCatalogNotTheExtension() {
        // S1：别名不识别、schema 不过滤 —— 这里按目录精确给出
        Completion alias = at("select * from sales.orders o where o.|", ext("", "amount", "customer_name", "item_id"));
        assertEquals(List.of("order_id", "customer_id", "order_date", "amount", "status"), labels(alias));
        assertEquals("catalog", alias.source());

        Completion cjk = at("select '中文', o.| from sales.orders o", null);
        assertEquals("select '中文', o.".length(), cjk.from(), "char offsets, not UTF-8 bytes");

        Completion schema = at("select * from sales.|", ext("", "customers", "inventory", "orders"));
        assertEquals(List.of("orders", "customers"), labels(schema), "main.inventory not offered");

        Completion table = at("select inventory.q| from inventory", null);
        assertEquals(List.of("qty"), labels(table));
        assertEquals("select inventory.".length(), table.from());
        assertEquals("select inventory.q".length(), table.to());
    }

    @Test
    void extensionResultsAreFilteredAndCatalogComesFirst() {
        Completion c = at("select * from sales.orders where amo|", ext("select * from sales.orders where ",
                "amount", "abort", "order_date"));
        assertEquals(List.of("amount"), labels(c), "prefix filter");
        assertEquals("extension", c.source());

        Completion mixed = at("select a| from sales.orders", ext("select a", "abort", "absolute", "amount"));
        assertEquals(List.of("amount", "abort", "absolute"), labels(mixed), "statement columns, then keywords");
        assertEquals("property", mixed.options().get(0).type());
        assertEquals("keyword", mixed.options().get(1).type());

        Completion empty = at("select * from |", ext("select * from ", "customers", "(", "abort", "inventory"));
        assertEquals(List.of("customers", "inventory"), labels(empty), "no keywords or symbols on an empty prefix");

        Completion fn = at("select str_spl|", ext("select str_spl", "str_split", "str_split_regex"));
        assertEquals(List.of("str_split", "str_split_regex"), labels(fn));
        assertEquals("function", fn.options().get(0).type());
    }

    @Test
    void withoutTheExtensionTheCatalogStillCompletes() {
        assertEquals(List.of("orders", "customers", "inventory", "sales", "main"), labels(at("select * from |", null)));
        assertEquals(List.of("customer_id", "customer_name", "customers"),
                labels(at("select * from sales.customers where cu|", null)), "statement columns, then tables");
        List<String> s = labels(at("select su|", null));
        assertEquals(List.of("sum"), s);
        List<String> kw = labels(at("sel|", null));
        assertEquals(List.of("SELECT"), kw);
        assertTrue(labels(at("select |", null)).isEmpty(), "nothing to suggest without a prefix or table");
        assertTrue(labels(at("select 'or|'", null)).isEmpty(), "inside a string");
    }

    @Test
    void formatPlanKeepsBarePlSqlBlocks() {
        assertEquals(List.of(new SqlAssist.Segment("select 1; -- a\nselect 2", true)), SqlAssist.formatPlan("select 1; -- a\nselect 2"));
        List<SqlAssist.Segment> plan = SqlAssist.formatPlan(
                "select 1;\n-- block\nbegin x := 1; if x > 0 then x := 2; end if; begin null; end; end;\nselect 2;");
        assertEquals(List.of(true, false, true), plan.stream().map(SqlAssist.Segment::format).toList(), plan.toString());
        assertTrue(plan.get(1).text().startsWith("-- block\nbegin x := 1;") && plan.get(1).text().endsWith("end; end;"),
                "the whole block, nested END included: " + plan.get(1).text());
        assertTrue(SqlAssist.isBarePlSql("/* x */ DECLARE n int; BEGIN null; END"));
        assertFalse(SqlAssist.isBarePlSql("do $$ begin null; end $$"));
        assertEquals("SELECT 1;\n\nbegin null; end;", SqlAssist.join(List.of("SELECT 1\n", "begin null; end;")));
        assertTrue(SqlAssist.formatPlan("  ").isEmpty());
    }
}
