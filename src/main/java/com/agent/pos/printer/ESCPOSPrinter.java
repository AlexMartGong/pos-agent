package com.agent.pos.printer;

import com.agent.pos.dto.SaleDetailDTO;
import com.agent.pos.dto.TicketDTO;
import com.agent.pos.dto.WeeklyReportDTO;
import com.agent.pos.dto.WeeklyReportDayDTO;

import javax.print.*;
import javax.print.attribute.HashPrintRequestAttributeSet;
import javax.print.attribute.PrintRequestAttributeSet;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public class ESCPOSPrinter {
    private static final String DEFAULT_PRINTER_PATH = "/dev/usb/lp0";
    private static final int DEFAULT_NETWORK_PORT = 9100;
    private static final int CONNECTION_TIMEOUT_MS = 5000;
    private static final int AVAILABILITY_TIMEOUT_MS = 2000;
    private static final Pattern IPv4_PATTERN = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)$"
    );

    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase().contains("windows");

    private static final byte[] INIT = {0x1B, 0x40};
    private static final byte[] CUT_PAPER = {0x1D, 0x56, 0x00};
    private static final byte[] CUT_PAPER_PARTIAL = {0x1D, 0x56, 0x01};
    private static final byte[] CUT_PAPER_FEED = {0x1D, 0x56, 0x42, 0x03};
    private static final byte[] LINE_FEED = {0x0A};
    private static final byte[] ALIGN_LEFT = {0x1B, 0x61, 0x00};
    private static final byte[] ALIGN_CENTER = {0x1B, 0x61, 0x01};
    private static final byte[] ALIGN_RIGHT = {0x1B, 0x61, 0x02};
    private static final byte[] BOLD_ON = {0x1B, 0x45, 0x01};
    private static final byte[] BOLD_OFF = {0x1B, 0x45, 0x00};
    private static final byte[] DOUBLE_HEIGHT_ON = {0x1B, 0x21, 0x10};
    private static final byte[] DOUBLE_WIDTH_ON = {0x1B, 0x21, 0x20};
    private static final byte[] DOUBLE_SIZE_ON = {0x1B, 0x21, 0x30};
    private static final byte[] NORMAL_SIZE = {0x1B, 0x21, 0x00};
    private static final byte[] UNDERLINE_ON = {0x1B, 0x2D, 0x01};
    private static final byte[] UNDERLINE_OFF = {0x1B, 0x2D, 0x00};
    private static final byte[] CHARSET_PC850 = {0x1B, 0x74, 0x02};
    private static final byte[] OPEN_DRAWER = {0x1B, 0x70, 0x00, 0x19, (byte) 0xFA};

    private static final int TICKET_WIDTH = 48;
    private static final String SEPARATOR = "------------------------------------------------";
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final DateTimeFormatter REPORT_DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter PRINTED_AT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    // ESC t 2 = PC850: ISO-8859-1 manda 'é' como 0xE9 (imprime 'Ú'); IBM850 la manda como 0x82. Vive en java.base.
    private static final Charset PC850 = Charset.forName("IBM850");

    private final String businessName;
    private final String businessAddress;
    private final String businessPhone;
    private final String printerPath;
    private final String printerName;
    private final int printerPort;
    private final String networkIp;

    public ESCPOSPrinter(String businessName, String businessAddress, String businessPhone,
                          String printerPath, String printerName, int printerPort, String networkIp) {
        this.businessName = businessName;
        this.businessAddress = businessAddress;
        this.businessPhone = businessPhone;
        this.printerPath = printerPath != null ? printerPath : DEFAULT_PRINTER_PATH;
        this.printerName = printerName;
        this.printerPort = printerPort > 0 ? printerPort : DEFAULT_NETWORK_PORT;
        this.networkIp = (networkIp != null && !networkIp.isEmpty()) ? networkIp : null;
    }

    public ESCPOSPrinter(String businessName, String businessAddress, String businessPhone,
                          String printerPath, String printerName, int printerPort) {
        this(businessName, businessAddress, businessPhone, printerPath, printerName, printerPort, null);
    }

    public ESCPOSPrinter(String businessName, String businessAddress, String businessPhone,
                          String printerPath, String printerName) {
        this(businessName, businessAddress, businessPhone, printerPath, printerName, DEFAULT_NETWORK_PORT);
    }

    public ESCPOSPrinter(String businessName, String businessAddress, String businessPhone, String printerPath) {
        this(businessName, businessAddress, businessPhone, printerPath, null, DEFAULT_NETWORK_PORT, null);
    }

    public ESCPOSPrinter(String businessName, String businessAddress, String businessPhone) {
        this(businessName, businessAddress, businessPhone, DEFAULT_PRINTER_PATH, null, DEFAULT_NETWORK_PORT, null);
    }

    public ESCPOSPrinter() {
        this("SAAS", "Tequila, Jalisco", "000-000-0000", DEFAULT_PRINTER_PATH, null, DEFAULT_NETWORK_PORT, null);
    }

    public void print(TicketDTO ticket) throws PrinterException, IOException {
        System.out.println("Generando comandos ESC/POS...");

        send(generateESCPOS(ticket), "Ticket #" + ticket.id());
    }

    public void printWeeklyReport(WeeklyReportDTO report) throws PrinterException, IOException {
        send(generateWeeklyReport(report), "Resumen semanal");
    }

    /** Unico transporte: red directa si printerPath es IPv4; si no, cable/OS con respaldo por Ethernet si networkIp esta configurado. */
    private void send(byte[] data, String description) throws PrinterException {
        if (isNetworkPrinter()) {
            printToNetworkPrinter(data, printerPath, printerPort, description);
            return;
        }

        if (hasNetworkFallback()) {
            try {
                if (IS_WINDOWS) {
                    printToWindowsPrinter(data, description);
                } else {
                    printToLinuxDevice(data, description);
                }
            } catch (PrinterException e) {
                System.out.println("[WARN] Impresion por cable fallo, intentando respaldo por Ethernet en " + networkIp);
                printToNetworkPrinter(data, networkIp, printerPort, description);
            }
            return;
        }

        if (IS_WINDOWS) {
            printToWindowsPrinter(data, description);
        } else {
            printToLinuxDevice(data, description);
        }
    }

    private void printToLinuxDevice(byte[] data, String description) throws PrinterException {
        System.out.println("Escribiendo a impresora (Linux): " + printerPath);

        try (FileOutputStream fos = new FileOutputStream(printerPath)) {
            fos.write(data);
            fos.flush();
            System.out.println("[OK] " + description + " enviado a impresora correctamente");
        } catch (IOException e) {
            System.err.println("[ERROR] Error escribiendo a impresora: " + e.getMessage());
            throw new PrinterException("No se pudo escribir en " + printerPath + ": " + e.getMessage(), e);
        }
    }

    private boolean isNetworkPrinter() {
        return isNetworkPrinterPath(printerPath);
    }

    public static boolean isNetworkPrinterPath(String path) {
        return path != null && IPv4_PATTERN.matcher(path).matches();
    }

    private boolean hasNetworkFallback() {
        return isNetworkPrinterPath(networkIp);
    }

    private void printToNetworkPrinter(byte[] data, String ip, int port, String description) throws PrinterException {
        System.out.println("Enviando a impresora de red (Ethernet): " + ip + ":" + port);

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), CONNECTION_TIMEOUT_MS);
            try (OutputStream out = socket.getOutputStream()) {
                out.write(data);
                out.flush();
            }
            System.out.println("[OK] " + description + " enviado a impresora de red correctamente");
        } catch (IOException e) {
            System.err.println("[ERROR] Error enviando a impresora de red: " + e.getMessage());
            throw new PrinterException("No se pudo conectar con la impresora de red " + ip + ":" + port + ": " + e.getMessage(), e);
        }
    }

    private void printToWindowsPrinter(byte[] data, String description) throws PrinterException {
        String effectivePrinterName = getEffectivePrinterName();
        System.out.println("Imprimiendo a impresora (Windows): " + effectivePrinterName);

        PrintService printService = findPrintService(effectivePrinterName);
        if (printService == null) {
            throw new PrinterException("Impresora no encontrada: " + effectivePrinterName +
                    ". Impresoras disponibles: " + getAvailablePrinters());
        }

        try {
            DocPrintJob printJob = printService.createPrintJob();
            DocFlavor flavor = DocFlavor.BYTE_ARRAY.AUTOSENSE;
            Doc doc = new SimpleDoc(data, flavor, null);
            PrintRequestAttributeSet attributes = new HashPrintRequestAttributeSet();

            printJob.print(doc, attributes);
            System.out.println("[OK] " + description + " enviado a impresora correctamente");
        } catch (javax.print.PrintException e) {
            System.err.println("[ERROR] Error de impresión: " + e.getMessage());
            throw new PrinterException("Error al imprimir en " + effectivePrinterName + ": " + e.getMessage(), e);
        }
    }

    private String getEffectivePrinterName() {
        if (printerName != null && !printerName.isEmpty()) {
            return printerName;
        }
        if (printerPath != null && !printerPath.startsWith("/dev/")) {
            return printerPath;
        }
        return null;
    }

    private PrintService findPrintService(String printerName) {
        if (printerName == null) {
            return null;
        }
        PrintService[] services = PrintServiceLookup.lookupPrintServices(null, null);
        for (PrintService service : services) {
            if (service.getName().equalsIgnoreCase(printerName) ||
                    service.getName().toLowerCase().contains(printerName.toLowerCase())) {
                return service;
            }
        }
        return null;
    }

    public String getAvailablePrinters() {
        PrintService[] services = PrintServiceLookup.lookupPrintServices(null, null);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < services.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(services[i].getName());
        }
        return sb.toString();
    }

    private boolean isDeliveryOrder(TicketDTO ticket) {
        return ticket.deliveryOrderId() != null && ticket.deliveryAddress() != null
                && !ticket.deliveryAddress().isEmpty();
    }

    public byte[] generateESCPOS(TicketDTO ticket) throws IOException {
        boolean isDelivery = isDeliveryOrder(ticket);

        if (isDelivery) {
            return generateDeliveryTicket(ticket);
        } else {
            return generateCashRegisterTicket(ticket);
        }
    }

    private byte[] generateCashRegisterTicket(TicketDTO ticket) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        buffer.write(INIT);
        buffer.write(OPEN_DRAWER);

        buffer.write(CHARSET_PC850);

        writeHeader(buffer, ticket);

        writeTicketInfoCashRegister(buffer, ticket);

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        writeDetails(buffer, ticket.saleDetails());

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        writeTotals(buffer, ticket);

        writeFooterCashRegister(buffer, ticket);

        buffer.write(LINE_FEED);
        buffer.write(CUT_PAPER_FEED);

        return buffer.toByteArray();
    }

    private byte[] generateDeliveryTicket(TicketDTO ticket) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        buffer.write(INIT);

        buffer.write(CHARSET_PC850);

        writeHeader(buffer, ticket);

        buffer.write(ALIGN_CENTER);
        buffer.write(BOLD_ON);
        buffer.write(DOUBLE_SIZE_ON);
        buffer.write("PEDIDO A DOMICILIO".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(NORMAL_SIZE);
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);

        writeTicketInfoDelivery(buffer, ticket);

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        writeDetails(buffer, ticket.saleDetails());

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        writeTotals(buffer, ticket);

        writeFooterDelivery(buffer, ticket);

        buffer.write(LINE_FEED);
        buffer.write(CUT_PAPER_FEED);

        return buffer.toByteArray();
    }

    private void writeTicketInfoCashRegister(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        buffer.write(ALIGN_LEFT);

        buffer.write(BOLD_ON);
        buffer.write(("TICKET #" + ticket.id()).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);

        if (ticket.datetime() != null) {
            buffer.write(("Fecha: " + ticket.datetime().format(DATE_FORMAT)).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.employeeName() != null) {
            buffer.write(("Cajero: " + ticket.employeeName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.customerName() != null && !ticket.customerName().isEmpty()) {
            buffer.write(("Cliente: " + ticket.customerName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.paymentMethodName() != null) {
            buffer.write(("Pago: " + ticket.paymentMethodName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(LINE_FEED);
    }

    private void writeTicketInfoDelivery(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        buffer.write(ALIGN_LEFT);

        buffer.write(BOLD_ON);
        buffer.write(DOUBLE_HEIGHT_ON);
        buffer.write(("PEDIDO #" + ticket.deliveryOrderId()).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(NORMAL_SIZE);
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);

        buffer.write(("Ticket Venta: #" + ticket.id()).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        if (ticket.datetime() != null) {
            buffer.write(("Fecha: " + ticket.datetime().format(DATE_FORMAT)).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(LINE_FEED);

        buffer.write(BOLD_ON);
        buffer.write("-------- DATOS DEL CLIENTE --------------------".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);

        if (ticket.customerName() != null && !ticket.customerName().isEmpty()) {
            buffer.write(("Nombre: " + ticket.customerName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.customerDiscount() != null && ticket.customerDiscount().compareTo(BigDecimal.ZERO) > 0) {
            buffer.write(("Descuento Cliente: " + formatPrice(ticket.customerDiscount())).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.customerPhone() != null && !ticket.customerPhone().isEmpty()) {
            buffer.write(("Telefono: " + ticket.customerPhone()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.deliveryAddress() != null && !ticket.deliveryAddress().isEmpty()) {
            buffer.write(BOLD_ON);
            buffer.write("Direccion:".getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(BOLD_OFF);
            buffer.write(LINE_FEED);
            writeWrappedText(buffer, ticket.deliveryAddress());
        }

        buffer.write(LINE_FEED);

        if (ticket.employeeName() != null) {
            buffer.write(("Atendio: " + ticket.employeeName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.paymentMethodName() != null) {
            buffer.write(("Forma de Pago: " + ticket.paymentMethodName()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(LINE_FEED);
    }

    private void writeWrappedText(ByteArrayOutputStream buffer, String text) throws IOException {
        if (text == null || text.isEmpty()) return;

        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + ESCPOSPrinter.TICKET_WIDTH, text.length());
            buffer.write(text.substring(start, end).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
            start = end;
        }
    }

    private void writeFooterCashRegister(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        buffer.write(LINE_FEED);
        buffer.write(ALIGN_CENTER);
        buffer.write(LINE_FEED);

        if (ticket.notes() != null && !ticket.notes().isEmpty()) {
            buffer.write(LINE_FEED);
            buffer.write(("Nota: " + ticket.notes()).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(LINE_FEED);
        buffer.write("Gracias por su compra!".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(ALIGN_LEFT);
    }

    private void writeFooterDelivery(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        buffer.write(LINE_FEED);
        buffer.write(ALIGN_CENTER);

        if (ticket.notes() != null && !ticket.notes().isEmpty()) {
            buffer.write(LINE_FEED);
            buffer.write(BOLD_ON);
            buffer.write("NOTAS:".getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(BOLD_OFF);
            buffer.write(LINE_FEED);
            writeWrappedText(buffer, ticket.notes());
        }

        buffer.write(LINE_FEED);
        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write("Gracias por su preferencia!".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(ALIGN_LEFT);
    }

    private void writeHeader(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        String name = fallback(ticket.businessName(), this.businessName);
        String address = fallback(ticket.businessAddress(), this.businessAddress);
        String phone = fallback(ticket.businessPhone(), this.businessPhone);

        buffer.write(ALIGN_CENTER);
        buffer.write(DOUBLE_SIZE_ON);
        buffer.write(name.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(NORMAL_SIZE);

        if (address != null && !address.isEmpty()) {
            buffer.write(address.getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }
        if (phone != null && !phone.isEmpty()) {
            buffer.write(("WhatsApp: " + phone).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }
        buffer.write(LINE_FEED);
    }

    private String fallback(String ticketValue, String classValue) {
        if (ticketValue != null && !ticketValue.isEmpty()) {
            return ticketValue;
        }
        return classValue;
    }

    private void writeDetails(ByteArrayOutputStream buffer, List<SaleDetailDTO> details) throws IOException {
        if (details == null || details.isEmpty()) {
            buffer.write("(Sin productos)".getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
            return;
        }

        buffer.write(BOLD_ON);
        buffer.write(formatDetailLine("CANT", "PRODUCTO", "PRECIO", "TOTAL").getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);
        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        for (SaleDetailDTO detail : details) {
            String productName = detail.productName() != null ? detail.productName() : "";
            String qty = formatQuantity(detail.quantity());
            String unitPrice = formatPrice(detail.unitPrice());
            String total = formatPrice(detail.subtotal());

            if (productName.length() <= 24) {
                buffer.write(formatDetailLine(qty, productName, unitPrice, total).getBytes(StandardCharsets.ISO_8859_1));
                buffer.write(LINE_FEED);
            } else {
                List<String> lines = splitProductName(productName);

                buffer.write(formatDetailLine(qty, lines.get(0), unitPrice, total).getBytes(StandardCharsets.ISO_8859_1));
                buffer.write(LINE_FEED);

                for (int i = 1; i < lines.size(); i++) {
                    buffer.write(formatDetailLine("", lines.get(i), "", "").getBytes(StandardCharsets.ISO_8859_1));
                    buffer.write(LINE_FEED);
                }
            }
        }
    }

    private List<String> splitProductName(String name) {
        List<String> lines = new java.util.ArrayList<>();

        if (name == null || name.isEmpty()) {
            lines.add("");
            return lines;
        }

        String remaining = name.trim();

        while (remaining.length() > 24) {
            int splitPos = remaining.lastIndexOf(' ', 24);

            if (splitPos <= 0) {
                splitPos = 24;
            }

            lines.add(remaining.substring(0, splitPos).trim());
            remaining = remaining.substring(splitPos).trim();
        }

        if (!remaining.isEmpty()) {
            lines.add(remaining);
        }

        return lines;
    }

    private void writeTotals(ByteArrayOutputStream buffer, TicketDTO ticket) throws IOException {
        buffer.write(ALIGN_RIGHT);

        buffer.write(("Subtotal: $" + formatPrice(ticket.subtotal())).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        if (ticket.discountAmount() != null && ticket.discountAmount().compareTo(BigDecimal.ZERO) > 0) {
            buffer.write(("Descuento: -$" + formatPrice(ticket.discountAmount())).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(BOLD_ON);
        buffer.write(DOUBLE_HEIGHT_ON);
        buffer.write(("TOTAL: $" + formatPrice(ticket.total())).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(NORMAL_SIZE);
        buffer.write(BOLD_OFF);
        buffer.write(LINE_FEED);

        if (ticket.amountTendered() != null && ticket.amountTendered().compareTo(BigDecimal.ZERO) > 0) {
            buffer.write(("Recibido: $" + formatPrice(ticket.amountTendered())).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        if (ticket.changeDue() != null && ticket.changeDue().compareTo(BigDecimal.ZERO) > 0) {
            buffer.write(("Cambio: $" + formatPrice(ticket.changeDue())).getBytes(StandardCharsets.ISO_8859_1));
            buffer.write(LINE_FEED);
        }

        buffer.write(ALIGN_LEFT);
    }

    private String formatDetailLine(String cant, String producto, String precio, String total) {
        int cantWidth = 5;
        int productoWidth = 24;
        int precioWidth = 8;
        int totalWidth = 8;

        cant = cant != null ? cant : "";
        producto = producto != null ? producto : "";
        precio = precio != null ? precio : "";
        total = total != null ? total : "";

        if (cant.length() > cantWidth) cant = cant.substring(0, cantWidth);
        if (producto.length() > productoWidth) producto = producto.substring(0, productoWidth);
        if (precio.length() > precioWidth) precio = precio.substring(0, precioWidth);
        if (total.length() > totalWidth) total = total.substring(0, totalWidth);

        return String.format("%" + cantWidth + "s %-" + productoWidth + "s %" + precioWidth + "s %" + totalWidth + "s",
                cant, producto, precio, total);
    }

    private String formatPrice(BigDecimal price) {
        if (price == null) return "0.00";
        return String.format("%.2f", price);
    }

    private String formatQuantity(BigDecimal qty) {
        if (qty == null) return "0";
        if (qty.stripTrailingZeros().scale() <= 0) {
            return qty.toBigInteger().toString();
        }
        return qty.toString();
    }

    byte[] generateWeeklyReport(WeeklyReportDTO report) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        buffer.write(INIT); // sin OPEN_DRAWER: es reporte, no cobro
        buffer.write(CHARSET_PC850);
        buffer.write(ALIGN_CENTER);

        if (businessName != null && !businessName.isBlank()) {
            buffer.write(BOLD_ON);
            writeLine(buffer, businessName);
            buffer.write(BOLD_OFF);
        }
        // ESC ! reinicia el bit de negrita: primero el tamano, despues ESC E
        buffer.write(DOUBLE_HEIGHT_ON);
        buffer.write(BOLD_ON);
        writeLine(buffer, "RESUMEN SEMANAL");
        buffer.write(NORMAL_SIZE);
        buffer.write(BOLD_OFF);
        if (report.startDate() != null && report.endDate() != null) {
            writeLine(buffer, "Del " + report.startDate().format(REPORT_DATE) + " al " + report.endDate().format(REPORT_DATE));
        }
        buffer.write(ALIGN_LEFT);
        writeLine(buffer, SEPARATOR);

        for (WeeklyReportDayDTO day : report.days()) {
            writeLine(buffer, leaderLine(day.dayName(), formatMoney(day.collected()), '.'));
        }
        writeLine(buffer, SEPARATOR);

        // Solo doble altura: doble ancho partiria la linea a 24 columnas
        buffer.write(DOUBLE_HEIGHT_ON);
        buffer.write(BOLD_ON);
        writeLine(buffer, leaderLine("TOTAL COBRADO:", formatMoney(report.totalCollected()), ' '));
        buffer.write(NORMAL_SIZE);
        buffer.write(BOLD_OFF);
        writeLine(buffer, leaderLine("Fiados:", formatMoney(report.totalOnCredit()), ' '));
        writeLine(buffer, leaderLine("Tickets:", String.valueOf(report.totalTickets()), ' '));

        buffer.write(LINE_FEED);
        buffer.write(ALIGN_CENTER);
        writeLine(buffer, "Impreso: " + LocalDateTime.now().format(PRINTED_AT));
        buffer.write(ALIGN_LEFT);
        buffer.write(LINE_FEED);
        buffer.write(CUT_PAPER_FEED);

        return buffer.toByteArray();
    }

    /** label + relleno + value = exactamente TICKET_WIDTH; el label se trunca si no cabe. */
    private static String leaderLine(String label, String value, char fill) {
        // dayName viene del cliente: sin quitar ESC/GS podria inyectar comandos (ej. abrir cajon) y romper el ancho
        label = label != null ? label.replaceAll("\\p{Cntrl}", "") : "";
        int maxLabel = Math.max(0, TICKET_WIDTH - value.length() - 1);
        if (label.length() > maxLabel) label = label.substring(0, maxLabel);
        return label + String.valueOf(fill).repeat(TICKET_WIDTH - label.length() - value.length()) + value;
    }

    // Locale.US fijo: en un Windows es_ES saldria "1.000,00"
    private static String formatMoney(BigDecimal amount) {
        return String.format(Locale.US, "$%,.2f", amount != null ? amount : BigDecimal.ZERO);
    }

    private static void writeLine(ByteArrayOutputStream buffer, String text) throws IOException {
        buffer.write(text.getBytes(PC850));
        buffer.write(LINE_FEED);
    }

    public void printTestPage() throws PrinterException, IOException {
        System.out.println("Generando página de prueba...");

        String printerInfo;
        if (isNetworkPrinter()) {
            printerInfo = printerPath + ":" + printerPort;
        } else if (IS_WINDOWS) {
            printerInfo = getEffectivePrinterName();
        } else {
            printerInfo = printerPath;
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        buffer.write(INIT);
        buffer.write(OPEN_DRAWER);
        buffer.write(CHARSET_PC850);
        buffer.write(ALIGN_CENTER);

        buffer.write(DOUBLE_SIZE_ON);
        buffer.write("PRINT TEST".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(NORMAL_SIZE);
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);

        buffer.write("POS Printer Agent".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write("Connection successful!".getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);

        if (isNetworkPrinter()) {
            buffer.write("Sistema: Red (Ethernet)".getBytes(StandardCharsets.ISO_8859_1));
        } else {
            buffer.write(("Sistema: " + (IS_WINDOWS ? "Windows" : "Linux")).getBytes(StandardCharsets.ISO_8859_1));
        }
        buffer.write(LINE_FEED);
        buffer.write(("Impresora: " + printerInfo).getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);

        buffer.write(SEPARATOR.getBytes(StandardCharsets.ISO_8859_1));
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);
        buffer.write(LINE_FEED);

        buffer.write(CUT_PAPER_FEED);

        send(buffer.toByteArray(), "Pagina de prueba");
    }

    public boolean isAvailable() {
        if (isNetworkPrinter()) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(printerPath, printerPort), AVAILABILITY_TIMEOUT_MS);
                return true;
            } catch (IOException e) {
                return false;
            }
        } else if (hasNetworkFallback()) {
            boolean cableAvailable = IS_WINDOWS
                    ? getEffectivePrinterName() != null && findPrintService(getEffectivePrinterName()) != null
                    : new File(printerPath).exists() && new File(printerPath).canWrite();
            if (cableAvailable) return true;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(networkIp, printerPort), AVAILABILITY_TIMEOUT_MS);
                return true;
            } catch (IOException e) {
                return false;
            }
        } else if (IS_WINDOWS) {
            String effectiveName = getEffectivePrinterName();
            return effectiveName != null && findPrintService(effectiveName) != null;
        } else {
            File printerDevice = new File(printerPath);
            return printerDevice.exists() && printerDevice.canWrite();
        }
    }

    public static boolean isWindows() {
        return IS_WINDOWS;
    }

    public static class PrinterException extends Exception {
        public PrinterException(String message) {
            super(message);
        }

        public PrinterException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Deprecated
    public static class USBException extends PrinterException {
        public USBException(String message) {
            super(message);
        }

        public USBException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}