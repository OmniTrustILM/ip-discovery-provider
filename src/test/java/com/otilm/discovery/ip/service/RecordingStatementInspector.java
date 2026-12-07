package com.otilm.discovery.ip.service;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import org.hibernate.resource.jdbc.spi.StatementInspector;

/**
 * Records every SQL statement Hibernate prepares, so a test can assert which ones reach the certificate table.
 *
 * <p>
 * Hibernate instantiates it from the class name a test passes in {@code hibernate.session_factory.statement_inspector},
 * so the record is static. Only contexts that set that property write to it, and a test clears it before acting.
 */
public class RecordingStatementInspector implements StatementInspector {

    // Word boundaries keep the certificate id sequence, ip_discovery_certificate_id_seq, out of the match.
    private static final Pattern CERTIFICATE_TABLE = Pattern
            .compile("\\bip_discovery_certificate\\b", Pattern.CASE_INSENSITIVE);

    private static final Queue<String> STATEMENTS = new ConcurrentLinkedQueue<>();

    @Override
    public String inspect(String sql) {
        STATEMENTS.add(sql);
        return sql;
    }

    static void clear() {
        STATEMENTS.clear();
    }

    /**
     * The statements recorded since the last {@link #clear()} that name the certificate table.
     */
    static List<String> onCertificateTable() {
        return STATEMENTS.stream().filter(sql -> CERTIFICATE_TABLE.matcher(sql).find()).toList();
    }
}
