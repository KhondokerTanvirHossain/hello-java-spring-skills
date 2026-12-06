package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.store.AuditRow;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("CsvExport")
class CsvExportTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Instant WHEN = Instant.parse("2026-12-06T10:15:30.123456Z");

    @Test
    @DisplayName("a comma, a quote and a line break are quoted as RFC 4180 says")
    void quotesCommaQuoteAndNewline() {
        assertThat(CsvExport.cell("a,b")).isEqualTo("\"a,b\"");
        assertThat(CsvExport.cell("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(CsvExport.cell("one\ntwo")).isEqualTo("\"one\ntwo\"");
        assertThat(CsvExport.cell("one\r\ntwo")).isEqualTo("\"one\r\ntwo\"");
        assertThat(CsvExport.cell("plain")).isEqualTo("plain");
        assertThat(CsvExport.cell(null)).isEmpty();
    }

    @Test
    @DisplayName("a cell that a spreadsheet would read as a formula gets a leading quote (Review Focus 1)")
    void csvNeutralisesFormulaCells() {
        assertThat(CsvExport.cell("=1+1")).isEqualTo("'=1+1");
        assertThat(CsvExport.cell("+1")).isEqualTo("'+1");
        assertThat(CsvExport.cell("-1")).isEqualTo("'-1");
        assertThat(CsvExport.cell("@x")).isEqualTo("'@x");
        assertThat(CsvExport.cell("\tx")).isEqualTo("'\tx");
        assertThat(CsvExport.cell("\rx")).isEqualTo("\"'\rx\"");
        assertThat(CsvExport.cell("=HYPERLINK(\"http://x\",\"y\")")).isEqualTo("\"'=HYPERLINK(\"\"http://x\"\",\"\"y\"\")\"");
        assertThat(CsvExport.cell("a=1")).isEqualTo("a=1");
    }

    @Test
    @DisplayName("every cell of a row is neutralised: actor, roles, purpose and the flattened changes")
    void everyCellOfARowIsNeutralised() {
        JsonNode changes = MAPPER.readTree("{\"-note\":{\"before\":null,\"after\":\"=HYPERLINK(1)\"}}");
        AuditRow row = new AuditRow("t:0", 1, UUID.randomUUID(), "svc", "1.0", "Booking", UUID.randomUUID(),
                UUID.randomUUID(), "UPDATED", "=cmd|' /C calc'!A0", "USER", List.of("@role"), WHEN, "-trace", null,
                changes, "+PURPOSE");

        String csv = CsvExport.row(row);

        assertThat(csv).endsWith("\r\n");
        assertThat(csv).contains(",'=cmd|' /C calc'!A0,").contains(",'@role,").contains(",'-trace,")
                .contains(",'+PURPOSE,").contains(",'-note: null → =HYPERLINK(1)");
    }

    @Test
    @DisplayName("changes flatten to field: before → after, joined by a semicolon")
    void flattensChanges() {
        JsonNode changes = MAPPER.readTree("""
                {"status":{"before":"REQUESTED","after":"CONFIRMED"},"reason":{"before":null,"after":"late"},
                 "slot":{"before":{"h":9},"after":{"h":10}}}""");

        assertThat(CsvExport.flattenChanges(changes))
                .isEqualTo("status: REQUESTED → CONFIRMED; reason: null → late; slot: {\"h\":9} → {\"h\":10}");
        assertThat(CsvExport.flattenChanges(MAPPER.createObjectNode())).isEmpty();
        assertThat(CsvExport.flattenChanges(null)).isEmpty();
    }

    @Test
    @DisplayName("the first row names the query and the export time")
    void headerRowHasQueryAndTime() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("subjectId", "abc");
        query.put("actor", "user-1");

        assertThat(CsvExport.headerRow(query, Instant.parse("2026-12-06T10:00:00Z")))
                .isEqualTo("# query: subjectId=abc&actor=user-1; exported at 2026-12-06T10:00:00Z\r\n");
        assertThat(CsvExport.headerRow(Map.of(), Instant.parse("2026-12-06T10:00:00Z")))
                .isEqualTo("# query: ; exported at 2026-12-06T10:00:00Z\r\n");
    }

    @Test
    @DisplayName("the column row names every column the rows carry")
    void columnRowMatchesRowWidth() {
        AuditRow row = new AuditRow("t:0", 1, UUID.randomUUID(), "svc", "1.0", "Booking", null, null, "VIEWED", "u",
                "USER", List.of("a", "b"), WHEN, null, null, MAPPER.createObjectNode(), null);

        assertThat(CsvExport.row(row).split(",", -1)).hasSameSizeAs(CsvExport.columnRow().split(",", -1));
        assertThat(CsvExport.row(row)).contains("a;b").contains("2026-12-06T10:15:30.123456Z");
    }
}
