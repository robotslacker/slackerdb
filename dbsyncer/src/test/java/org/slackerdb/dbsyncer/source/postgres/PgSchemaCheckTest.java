package org.slackerdb.dbsyncer.source.postgres;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbsyncer.model.SourceTable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PgSchemaCheckTest {

    private static SourceTable known() {
        SourceTable table = new SourceTable("public", "t", "postgres");
        table.pgRelid = 4_000_000_000L;
        table.columns.add(column("k", 23, -1, 1, false));
        table.columns.add(column("s", 1043, 24, 2, false));
        table.columns.add(column("g", 23, -1, 3, true));
        table.primaryKey.add("k");
        return table;
    }

    private static SourceTable.SourceColumn column(String name, int oid, int typmod, int attnum, boolean generated) {
        SourceTable.SourceColumn column = new SourceTable.SourceColumn(name, "", 0, 0, 0);
        column.pgTypeOid = oid;
        column.pgBaseTypeOid = oid;
        column.pgTypmod = typmod;
        column.pgAttnum = attnum;
        column.generated = generated;
        return column;
    }

    private static PgOutputDecoder.RelationInfo relation(String table, PgOutputDecoder.ColumnInfo... columns) {
        // OID 超过 2^31：消息里按有符号 int32 读
        PgOutputDecoder.RelationInfo relation = new PgOutputDecoder.RelationInfo((int) 4_000_000_000L, "public",
                table, 'd');
        relation.columns.addAll(List.of(columns));
        return relation;
    }

    @Test
    void sameRelationHasNoDifferences() {
        // 生成列不在 Relation 消息里
        assertEquals(List.of(), PgSchemaCheck.relationDifferences(known(), relation("t",
                new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                new PgOutputDecoder.ColumnInfo("s", false, 1043, 24))));
    }

    @Test
    void reportsEveryKindOfChange() {
        assertEquals(List.of("column c added"), PgSchemaCheck.relationDifferences(known(), relation("t",
                new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                new PgOutputDecoder.ColumnInfo("s", false, 1043, 24),
                new PgOutputDecoder.ColumnInfo("c", false, 23, -1))));
        assertEquals(List.of("column s removed"), PgSchemaCheck.relationDifferences(known(), relation("t",
                new PgOutputDecoder.ColumnInfo("k", true, 23, -1))));
        assertEquals(List.of("column s type modifier 24 -> 54"), PgSchemaCheck.relationDifferences(known(),
                relation("t", new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                        new PgOutputDecoder.ColumnInfo("s", false, 1043, 54))));
        assertEquals(List.of("column k type OID 23 -> 20"), PgSchemaCheck.relationDifferences(known(),
                relation("t", new PgOutputDecoder.ColumnInfo("k", true, 20, -1),
                        new PgOutputDecoder.ColumnInfo("s", false, 1043, 24))));
        assertEquals(List.of("column 2 is s2, was s"), PgSchemaCheck.relationDifferences(known(),
                relation("t", new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                        new PgOutputDecoder.ColumnInfo("s2", false, 1043, 24))));
        List<String> renamed = PgSchemaCheck.relationDifferences(known(), relation("t2",
                new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                new PgOutputDecoder.ColumnInfo("s", false, 1043, 24)));
        assertEquals(List.of("table renamed to public.t2"), renamed);
    }

    @Test
    void unknownTypmodFromOlderLayoutsIsNotCompared() {
        SourceTable table = known();
        table.columns.get(1).pgTypmod = SourceTable.UNKNOWN_TYPMOD;
        assertEquals(List.of(), PgSchemaCheck.relationDifferences(table, relation("t",
                new PgOutputDecoder.ColumnInfo("k", true, 23, -1),
                new PgOutputDecoder.ColumnInfo("s", false, 1043, 54))));
    }

    @Test
    void layoutRoundTripKeepsCatalogIdentity() {
        SourceTable copy = SourceTable.fromJson(known().toJson());
        assertEquals(4_000_000_000L, copy.pgRelid);
        assertEquals(24, copy.columns.get(1).pgTypmod);
        assertEquals(2, copy.columns.get(1).pgAttnum);
        // 旧版本保存的结构没有这些字段
        SourceTable old = SourceTable.fromJson(known().toJson().replace("\"pgTypmod\"", "\"x\""));
        assertEquals(SourceTable.UNKNOWN_TYPMOD, old.columns.get(1).pgTypmod);
        assertTrue(PgSchemaCheck.pauseMessage("public.t", List.of("column c added"), "on the source")
                .contains("Run resync"));
    }
}
