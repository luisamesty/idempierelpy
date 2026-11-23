package org.moli.process;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;

import org.adempiere.util.IProcessUI;
import org.amerp.amnmodel.MAMN_Payroll_Assist_Row;
import org.compiere.model.MMessage;
import org.compiere.model.MNote;
import org.compiere.process.ProcessInfoParameter;
import org.compiere.process.SvrProcess;
import org.compiere.util.DB;
import org.compiere.util.Env;
import org.compiere.util.Msg;
import org.compiere.util.Trx;

public class MOLIImportHikCentralToRow extends SvrProcess {

    private Timestamp p_RefDateIni = null;
    private Timestamp p_RefDateEnd = null;
    private int p_AD_Client_ID = 0;
    private int p_AD_Org_ID = 0;
    private boolean p_IsScheduled = false;

    // Parámetros de conexión a BBDD externa HikCentral
    private String p_DBHost = "localhost";
    private String p_DBPort = "5432";
    private String p_DBName = "hikcentral";
    private String p_DBUser = "postgres";
    private String p_DBPassword = "Sofi@2015";
    private String p_SchedulerName = null;
    
    private IProcessUI processMonitor = null;
    private String paramMsg = "";
    private String fechasMsg = "";

    private static final String EVENT_TS_EXPR = "COALESCE(datetime, (datetrx + timetrx))";
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_LIST_ITEMS = 500;

    private final Map<String, Integer> assistUnitCache = new HashMap<>();

    @Override
    protected void prepare() {
        ProcessInfoParameter[] paras = getParameter();
        for (ProcessInfoParameter para : paras) {
            String paraName = para.getParameterName();
            if ("AD_Client_ID".equals(paraName)) {
                p_AD_Client_ID = para.getParameterAsInt();
            } else if ("AD_Org_ID".equals(paraName)) {
                p_AD_Org_ID = para.getParameterAsInt();
            } else if ("RefDateIni".equals(paraName)) {
                p_RefDateIni = para.getParameterAsTimestamp();
            } else if ("RefDateEnd".equals(paraName)) {
                p_RefDateEnd = para.getParameterAsTimestamp();
            } else if ("IsScheduled".equals(paraName)) {
                p_IsScheduled = para.getParameterAsBoolean();
            } else if ("DBHost".equals(paraName) || "Host".equals(paraName)) {
                p_DBHost = para.getParameterAsString();
            } else if ("DBPort".equals(paraName) || "HostPort".equals(paraName)) {
                p_DBPort = para.getParameterAsString();
            } else if ("DBName".equals(paraName) || "DatabaseInfo".equals(paraName)) {
                p_DBName = para.getParameterAsString();
            } else if ("DBUser".equals(paraName)) {
                p_DBUser = para.getParameterAsString();
            } else if ("DBPassword".equals(paraName) || "Password".equals(paraName)) {
                p_DBPassword = para.getParameterAsString();
            } else if ("SchedulerName".equals(paraName) || "SchedulerTag".equals(paraName)) {
                p_SchedulerName = para.getParameterAsString();
            } else {
                log.log(Level.SEVERE, "Unknown Parameter: " + paraName);
            }
        }

        if (p_AD_Client_ID == 0) {
            p_AD_Client_ID = Env.getAD_Client_ID(getCtx());
        }
        if (p_AD_Org_ID == 0) {
            p_AD_Org_ID = Env.getAD_Org_ID(getCtx());
        }

        if (p_RefDateIni == null) {
            LocalDate firstDayOfMonth = LocalDate.now().withDayOfMonth(1);
            p_RefDateIni = Timestamp.valueOf(firstDayOfMonth.atStartOfDay());
            paramMsg += ">>> RefDateIni no recibido. Se asigna primer día del mes actual: " + p_RefDateIni + "\r\n";
        }

        if (p_RefDateEnd == null) {
            LocalDate today = LocalDate.now();
            p_RefDateEnd = Timestamp.valueOf(today.atStartOfDay());
            paramMsg += ">>> RefDateEnd no recibido. Se asigna fecha actual sin hora: " + p_RefDateEnd + "\r\n";
        }

        paramMsg += "Parámetros enviados: AD_Client_ID=" + p_AD_Client_ID
                + " | AD_Org_ID=" + p_AD_Org_ID
                + " | DateIni=" + p_RefDateIni
                + " | DateEnd=" + p_RefDateEnd
                + " | HikCentralDB=" + p_DBHost + ":" + p_DBPort + "/" + p_DBName
                + " | Schedule=" + p_IsScheduled
                + " | Origen=" + getExecutionSourceLabel() + "\r\n";
        log.warning(paramMsg);
    }

    @Override
    protected String doIt() throws Exception {
        Properties ctx = getCtx();
        int rowsSaved = 0;
        int insertedCount = 0;
        int updatedCount = 0;
        int rowCount = 0;
        List<String> processedList = new ArrayList<>();

        Calendar cal = Calendar.getInstance();
        cal.setTime(p_RefDateIni);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        p_RefDateIni = new Timestamp(cal.getTimeInMillis());

        cal.setTime(p_RefDateEnd);
        cal.set(Calendar.HOUR_OF_DAY, 23);
        cal.set(Calendar.MINUTE, 59);
        cal.set(Calendar.SECOND, 59);
        cal.set(Calendar.MILLISECOND, 999);
        p_RefDateEnd = new Timestamp(cal.getTimeInMillis());

        fechasMsg += "Fecha / Hora actualizadas:  DateIni=" + p_RefDateIni
                + " | DateEnd=" + p_RefDateEnd
                + "\r\n";
        log.warning(fechasMsg);

        String countSql = "SELECT COUNT(*) FROM ( "
                + "SELECT DISTINCT ON (pin, event_ts) id "
                + "FROM ( "
                + "  SELECT id, TRIM(pin) AS pin, " + EVENT_TS_EXPR + " AS event_ts "
                + "  FROM public.hik_central_logs "
                + "  WHERE pin IS NOT NULL AND TRIM(pin) <> '' "
                + "    AND " + EVENT_TS_EXPR + " >= ? "
                + "    AND " + EVENT_TS_EXPR + " <= ? "
                + ") base "
                + "WHERE event_ts IS NOT NULL "
                + "ORDER BY pin, event_ts, id "
                + ") dedup";

        String batchSql = "SELECT id, pin, event_ts, device_name, device_serial_no, person_name, "
                + "       card_number, status, authentication_type, reader_name, direction, resource_name "
                + "FROM ( "
                + "  SELECT DISTINCT ON (pin, event_ts) "
                + "         id, pin, event_ts, device_name, device_serial_no, person_name, "
                + "         card_number, status, authentication_type, reader_name, direction, resource_name "
                + "  FROM ( "
                + "    SELECT id, TRIM(pin) AS pin, " + EVENT_TS_EXPR + " AS event_ts, "
                + "           device_name, device_serial_no, person_name, "
                + "           card_number, status, authentication_type, reader_name, direction, resource_name "
                + "    FROM public.hik_central_logs "
                + "    WHERE pin IS NOT NULL AND TRIM(pin) <> '' "
                + "      AND " + EVENT_TS_EXPR + " >= ? "
                + "      AND " + EVENT_TS_EXPR + " <= ? "
                + "  ) base "
                + "  WHERE event_ts IS NOT NULL "
                + "  ORDER BY pin, event_ts, id "
                + ") dedup "
                + "ORDER BY pin, event_ts, id "
                + "LIMIT ? OFFSET ?";

        processMonitor = Env.getProcessUI(ctx);

        try (Connection hikConn = getHikCentralConnection()) {
            try (PreparedStatement countStmt = hikConn.prepareStatement(countSql)) {
                countStmt.setTimestamp(1, p_RefDateIni);
                countStmt.setTimestamp(2, p_RefDateEnd);
                try (ResultSet countRs = countStmt.executeQuery()) {
                    if (countRs.next()) {
                        rowCount = countRs.getInt(1);
                    }
                }
            }

            int batchSize = 1000;
            int offset = 0;
            int rowNumber = 0;

            while (offset < rowCount) {
                Trx trx = Trx.get(Trx.createTrxName("HikCentral_To_Row"), true);
                List<AssistEntry> batchEntries = new ArrayList<>();
                int batchSavedCount = 0;

                try {
                    try (PreparedStatement pstmt = hikConn.prepareStatement(batchSql)) {
                        pstmt.setTimestamp(1, p_RefDateIni);
                        pstmt.setTimestamp(2, p_RefDateEnd);
                        pstmt.setInt(3, batchSize);
                        pstmt.setInt(4, offset);

                        try (ResultSet rs = pstmt.executeQuery()) {
                            while (rs.next()) {
                                rowNumber++;
                                String pin = normalizePin(rs.getString("pin"));
                                if (pin.isEmpty()) {
                                    continue;
                                }
                                Timestamp eventTs = rs.getTimestamp("event_ts");
                                String deviceName = rs.getString("device_name");
                                String deviceSerialNo = rs.getString("device_serial_no");
                                String readerName = rs.getString("reader_name");
                                String personName = rs.getString("person_name");
                                String direction = rs.getString("direction");

                                if (!p_IsScheduled && processMonitor != null && rowCount > 0) {
                                    int percent = (int) (100.0 * rowNumber / rowCount);
                                    String msg = String.format("%-8s/%-8s (%3d%%) PIN:%-10s Fecha:%s",
                                            rowNumber, rowCount, percent, pin, eventTs);
                                    processMonitor.statusUpdate(msg);
                                }

                                MAMN_Payroll_Assist_Row assistRow = buildAssistRow(
                                        ctx, p_AD_Client_ID, p_AD_Org_ID,
                                        pin, eventTs, deviceName, deviceSerialNo, readerName, personName, direction,
                                        trx.getTrxName());
                                if (assistRow != null) {
                                    batchEntries.add(new AssistEntry(
                                            assistRow, pin, personName, eventTs, deviceName, deviceSerialNo));
                                }
                            }
                        }
                    }

                    for (AssistEntry entry : batchEntries) {
                        boolean isNewRecord = entry.row.is_new();
                        entry.row.saveEx();
                        batchSavedCount++;
                        if (isNewRecord) {
                            insertedCount++;
                        } else {
                            updatedCount++;
                        }

                        if (processedList.size() < MAX_LIST_ITEMS) {
                            String actionLabel = isNewRecord ? "INSERTADO (nuevo)" : "ACTUALIZADO (existente)";
                            String cleanName = (entry.personName != null && !entry.personName.isBlank())
                                    ? entry.personName.trim()
                                    : "(Sin nombre)";
                            String formattedTs = (entry.eventTs != null)
                                    ? entry.eventTs.toLocalDateTime().format(TS_FMT)
                                    : "-";
                            String deviceLabel = formatDeviceLabel(entry.deviceName, entry.deviceSerialNo);

                            processedList.add(String.format(
                                    "- [%s] PIN: %s | Nombre: %s | Hora: %s | Dispositivo: %s",
                                    actionLabel, entry.pin, cleanName, formattedTs, deviceLabel));
                        }
                    }

                    trx.commit();
                    rowsSaved += batchSavedCount;
                } catch (Exception e) {
                    trx.rollback();
                    log.log(Level.SEVERE, "Error guardando lote en AMN_Payroll_Assist_Row desde offset " + offset, e);
                    throw e;
                } finally {
                    trx.close();
                }

                offset += batchSize;

                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Exception e) {
            log.log(Level.SEVERE, "Error en importación HikCentral -> AMN_Payroll_Assist_Row", e);
            return Msg.getMsg(ctx, "ProcessFailed");
        }

        String listOutput = buildProcessedListOutput(
                processedList, rowsSaved, insertedCount, updatedCount, rowCount);
        writeProcessLog(listOutput);
        sendNotification(ctx, "N", listOutput);
        log.warning("MOLIImportHikCentralToRow - Marcajes procesados:\r\n" + listOutput);

        return "@Processed@ " + rowCount + " - @Updated@ " + rowsSaved;
    }

    private String normalizePin(String pin) {
        if (pin == null) {
            return "";
        }
        String trimmed = pin.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String withoutLeadingZeros = trimmed.replaceFirst("^0+(?!$)", "");
        return withoutLeadingZeros.isEmpty() ? "0" : withoutLeadingZeros;
    }

    private String buildProcessedListOutput(
            List<String> items, int rowsSaved, int insertedCount, int updatedCount, int rowCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("Origen ejecución: ").append(getExecutionSourceLabel()).append("\r\n");
        sb.append("Marcajes guardados/actualizados: ").append(rowsSaved)
          .append(" (Insertados: ").append(insertedCount)
          .append(", Actualizados: ").append(updatedCount)
          .append(") / Total leídos: ").append(rowCount).append("\r\n");

        if (items.isEmpty()) {
            sb.append("(No hubo registros nuevos ni pendientes de actualizar)\r\n");
            return sb.toString();
        }

        for (String line : items) {
            sb.append(line).append("\r\n");
        }

        if (rowsSaved > items.size()) {
            sb.append("... y ").append(rowsSaved - items.size()).append(" registro(s) adicional(es).\r\n");
        }
        return sb.toString();
    }

    private String formatDeviceLabel(String deviceName, String deviceSerialNo) {
        String name = (deviceName != null) ? deviceName.trim() : "";
        String serial = (deviceSerialNo != null) ? deviceSerialNo.trim() : "";

        if (!name.isEmpty() && !serial.isEmpty()) {
            return name + " (" + serial + ")";
        }
        if (!name.isEmpty()) {
            return name;
        }
        if (!serial.isEmpty()) {
            return serial;
        }
        return "(Sin dispositivo)";
    }

    private String getExecutionSourceLabel() {
        if (p_SchedulerName != null && !p_SchedulerName.isBlank()) {
            return p_SchedulerName.trim();
        }
        return p_IsScheduled ? "Scheduler (sin etiqueta)" : "Manual";
    }
    
    private static class AssistEntry {
        final MAMN_Payroll_Assist_Row row;
        final String pin;
        final String personName;
        final Timestamp eventTs;
        final String deviceName;
        final String deviceSerialNo;

        AssistEntry(
                MAMN_Payroll_Assist_Row row,
                String pin,
                String personName,
                Timestamp eventTs,
                String deviceName,
                String deviceSerialNo) {
            this.row = row;
            this.pin = pin;
            this.personName = personName;
            this.eventTs = eventTs;
            this.deviceName = deviceName;
            this.deviceSerialNo = deviceSerialNo;
        }
    }

    private Connection getHikCentralConnection() throws SQLException {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            try {
                DriverManager.registerDriver(new org.postgresql.Driver());
            } catch (Exception ignored) {
            }
        }
        String url = "jdbc:postgresql://" + p_DBHost + ":" + p_DBPort + "/" + p_DBName;
        return DriverManager.getConnection(url, p_DBUser, p_DBPassword);
    }

    private MAMN_Payroll_Assist_Row buildAssistRow(
            Properties ctx,
            int adClientId,
            int adOrgId,
            String pin,
            Timestamp eventTs,
            String deviceName,
            String deviceSerialNo,
            String readerName,
            String personName,
            String direction,
            String trxName) throws Exception {

        String normalizedPin = normalizePin(pin);
        if (normalizedPin.isEmpty() || eventTs == null) {
            return null;
        }

        Timestamp minuteStart = Timestamp.valueOf(
                eventTs.toLocalDateTime().withSecond(0).withNano(0));
        Timestamp minuteEnd = Timestamp.valueOf(
                eventTs.toLocalDateTime().withSecond(59).withNano(999_999_999));

        String existingSql = "SELECT AMN_Payroll_Assist_Row_ID FROM AMN_Payroll_Assist_Row "
                + "WHERE AD_Client_ID=? AND AD_Org_ID=? "
                + "AND COALESCE(NULLIF(REGEXP_REPLACE(TRIM(PIN), '^0+(?!$)', ''), ''), '0') = ? "
                + "AND AMN_DateTime BETWEEN ? AND ? "
                + "ORDER BY AMN_Payroll_Assist_Row_ID ASC";
        int existingId = DB.getSQLValueEx(
                trxName, existingSql, adClientId, adOrgId, normalizedPin, minuteStart, minuteEnd);

        Timestamp dateTrx = Timestamp.valueOf(
                eventTs.toLocalDateTime().toLocalDate().atStartOfDay());
        int assistUnitId = resolveAssistUnitId(adClientId, deviceSerialNo, trxName);

        if (existingId > 0) {
            MAMN_Payroll_Assist_Row existingRow = new MAMN_Payroll_Assist_Row(ctx, existingId, trxName);
            boolean needsUpdate = false;

            if (!normalizedPin.equals(existingRow.getPIN())) {
                existingRow.setPIN(normalizedPin);
                needsUpdate = true;
            }
            if (existingRow.getDateTrx() == null) {
                existingRow.setDateTrx(dateTrx);
                needsUpdate = true;
            }
            if (existingRow.getAMN_Payroll_Assist_Unit_ID() <= 0 && assistUnitId > 0) {
                existingRow.setAMN_Payroll_Assist_Unit_ID(assistUnitId);
                needsUpdate = true;
            }
            return needsUpdate ? existingRow : null;
        }

        MAMN_Payroll_Assist_Row row = new MAMN_Payroll_Assist_Row(ctx, 0, trxName);
        row.set_ValueOfColumn("AD_Client_ID", adClientId);
        row.setAD_Org_ID(adOrgId);
        row.setIsActive(true);
        row.setPIN(normalizedPin);
        row.setAMN_DateTime(eventTs);
        row.setDateTrx(dateTrx);
        if (assistUnitId > 0) {
            row.setAMN_Payroll_Assist_Unit_ID(assistUnitId);
        }
        row.setIsVerified(false);

        return row;
    }

    private int resolveAssistUnitId(int adClientId, String deviceSerialNo, String trxName) throws Exception {
        if (deviceSerialNo == null || deviceSerialNo.isBlank()) {
            return 0;
        }

        String serialKey = deviceSerialNo.trim();
        String cacheKey = adClientId + "|" + serialKey;
        if (assistUnitCache.containsKey(cacheKey)) {
            return assistUnitCache.get(cacheKey);
        }

        String sql = "SELECT AMN_Payroll_Assist_Unit_ID "
                + "FROM AMN_Payroll_Assist_Unit "
                + "WHERE AD_Client_ID=? AND IsActive='Y' AND TRIM(Value)=? "
                + "ORDER BY AMN_Payroll_Assist_Unit_ID ASC";
        int unitId = DB.getSQLValueEx(trxName, sql, adClientId, serialKey);
        int resolved = Math.max(unitId, 0);

        assistUnitCache.put(cacheKey, resolved);
        return resolved;
    }

    private void sendNotification(Properties ctx, String notificationType, String notificationMessage) {
        if ("N".equalsIgnoreCase(notificationType)) {
            SimpleDateFormat dateFormat = new SimpleDateFormat("dd/MM/yyyy");
            MNote note = new MNote(ctx, "ImportAttendance", getAD_User_ID(), null);
            note.setTextMsg(notificationMessage);
            note.setDescription(MMessage.get(ctx, "ImportAttendance")
                    + Msg.translate(ctx, "From") + " "
                    + Msg.getElement(ctx, "RefDateIni") + ":" + dateFormat.format(p_RefDateIni) + " "
                    + Msg.translate(ctx, "To") + " "
                    + Msg.getElement(ctx, "RefDateEnd") + ":" + dateFormat.format(p_RefDateEnd));
            note.setAD_Table_ID(MAMN_Payroll_Assist_Row.Table_ID);
            note.setRecord_ID(0);
            note.setAD_Org_ID(0);
            note.setAD_User_ID(getAD_User_ID());
            note.saveEx();
        }
    }

    private void writeProcessLog(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        String[] lines = message.split("\\r?\\n");
        for (String line : lines) {
            if (!line.isEmpty()) {
                addLog(line);
            }
        }
    }
}