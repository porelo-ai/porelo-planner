package org.fuin.porelo.planner.app;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import java.util.Collection;

/** Sends the log records while the switch is on, each with the listed attributes alone. */
final class ListedLogs implements LogRecordExporter {

    private final LogRecordExporter to;

    private final TelemetrySwitch sending;

    /**
     * Makes the exporter.
     *
     * @param to sends the records
     * @param sending whether they are sent
     */
    ListedLogs(final LogRecordExporter to, final TelemetrySwitch sending) {
        this.to = to;
        this.sending = sending;
    }

    @Override
    public CompletableResultCode export(final Collection<LogRecordData> logs) {
        if (!sending.on()) {
            return CompletableResultCode.ofSuccess();
        }
        final CompletableResultCode sent =
                to.export(logs.stream().<LogRecordData>map(ListedLog::new).toList());
        sent.whenComplete(
                () -> {
                    if (!sent.isSuccess()) {
                        sending.lost();
                    }
                });
        return sent;
    }

    @Override
    public CompletableResultCode flush() {
        return to.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return to.shutdown();
    }
}
