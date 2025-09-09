package org.example;

import static spark.Spark.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.mail.*;
import jakarta.mail.internet.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import java.sql.*;
import java.util.*;

public class WebhookServer {

    // Jackson ObjectMapper для парсинга JSON
    private static final ObjectMapper mapper = new ObjectMapper();

    // Параметры подключения к базе (лучше вынести в настройки или переменные окружения)
    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASSWORD = System.getenv("DB_PASSWORD");


    public static void main(String[] args) {
        // Настройка сервера Spark
        System.setProperty("java.net.preferIPv4Stack", "true");
        ipAddress("0.0.0.0"); // слушать на всех интерфейсах
        port(5003);

        // Добавляем CORS заголовки и тип ответа JSON для всех запросов
        before((req, res) -> {
            res.header("Access-Control-Allow-Origin", "*");
            res.type("application/json");
        });

        // Основной обработчик POST-запроса на /webhook
        post("/webhook", (request, response) -> {
            List<File> tempFiles = new ArrayList<>(); // для временных файлов вложений
            Connection dbConn = null;

            try {
                dbConn = connectToDatabase(); // подключаемся к базе

                String clientIp = request.ip(); // IP клиента для логов
                System.out.println("\n📨 Новый запрос от IP: " + clientIp);

                // Парсим JSON тело запроса
                JsonNode json = mapper.readTree(request.body());

                // Проверяем наличие обязательных полей
                if (!json.has("apiKey") || !json.has("email") || !json.has("fileContentBase64")) {
                    throw new IllegalArgumentException("Отсутствует apiKey, email или fileContentBase64");
                }

                // Читаем из JSON данные
                String apiKey = json.get("apiKey").asText();
                String toEmail = json.get("email").asText();

                JsonNode filesNode = json.get("fileContentBase64");
                if (filesNode == null || !filesNode.isArray() || filesNode.size() == 0) {
                    throw new IllegalArgumentException("fileContentBase64 должен содержать хотя бы один файл");
                }

                // Формируем тело письма из первого файла, если нет явного body
                String firstFileFull = filesNode.get(0).asText();
                String[] firstParts = firstFileFull.split(":", 2);
                if (firstParts.length != 2) throw new IllegalArgumentException("fileContentBase64 должен содержать имя:base64");

                String firstFilename = firstParts[0];
                int dotIndex = firstFilename.lastIndexOf('.');
                String defaultBody = (dotIndex == -1) ? firstFilename : firstFilename.substring(0, dotIndex);

                String subject = json.has("subject") ? json.get("subject").asText() : "Файл";
                String body = json.has("body") ? json.get("body").asText() : defaultBody;

                // Получаем SMTP настройки из БД по apiKey
                SmtpConfig smtp = getSmtpConfigByApiKey(dbConn, apiKey);
                if (smtp == null) {
                    throw new SecurityException("Неверный apiKey");
                }

                // Конфигурируем свойства SMTP соединения
                Properties props = new Properties();
                props.put("mail.smtp.host", smtp.host);
                props.put("mail.smtp.port", String.valueOf(smtp.port));
                props.put("mail.smtp.auth", "true");
                if (smtp.secure) {
                    props.put("mail.smtp.starttls.enable", "true");
                    props.put("mail.smtp.ssl.protocols", "TLSv1.2");
                }
                // Таймауты для стабильности
                props.put("mail.smtp.connectiontimeout", "15000");
                props.put("mail.smtp.timeout", "15000");
                props.put("mail.smtp.writetimeout", "15000");

                // Создаем сессию с аутентификацией
                Session session = Session.getInstance(props, new Authenticator() {
                    protected PasswordAuthentication getPasswordAuthentication() {
                        return new PasswordAuthentication(smtp.from, smtp.password);
                    }
                });

                // Формируем письмо
                MimeMessage message = new MimeMessage(session);
                message.setFrom(new InternetAddress(smtp.from));
                message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(toEmail));
                message.setRecipients(Message.RecipientType.CC, InternetAddress.parse(smtp.from)); // копия себе
                message.setSubject(subject);

                // Текстовая часть письма
                MimeBodyPart textPart = new MimeBodyPart();
                textPart.setText(body);

                // Мультипарт для тела + вложений
                MimeMultipart multipart = new MimeMultipart();
                multipart.addBodyPart(textPart);

                // Обрабатываем все файлы, создаем временные файлы для вложений
                for (JsonNode fileNode : filesNode) {
                    String full = fileNode.asText();
                    String[] parts = full.split(":", 2);
                    if (parts.length != 2) throw new IllegalArgumentException("fileContentBase64 должен содержать имя:base64");

                    String filename = parts[0];
                    String fileData = parts[1];

                    int dotIdx = filename.lastIndexOf('.');
                    String prefix = (dotIdx == -1) ? filename : filename.substring(0, dotIdx);
                    String suffix = (dotIdx == -1) ? null : filename.substring(dotIdx);
                    if (prefix.length() < 3) prefix = (prefix + "___").substring(0, 3);

                    // Создаем временный файл с декодированными данными
                    File tempFile = Files.createTempFile(prefix, suffix).toFile();
                    tempFiles.add(tempFile);
                    Files.write(tempFile.toPath(), Base64.getDecoder().decode(fileData));

                    // Добавляем вложение к письму
                    MimeBodyPart attachmentPart = new MimeBodyPart();
                    attachmentPart.attachFile(tempFile);
                    attachmentPart.setFileName(filename);
                    multipart.addBodyPart(attachmentPart);
                }

                // Устанавливаем содержимое письма
                message.setContent(multipart);

                System.out.println("📤 Отправка письма на: " + toEmail + " (CC: " + smtp.from + ")");
                Transport.send(message);
                System.out.println("✅ Письмо успешно отправлено!");

                // Логируем успешную отправку в базу
                Logger.logEmail(dbConn, apiKey, toEmail, subject, "SUCCESS", clientIp, null);

                response.status(200);
                return "{\"status\":\"OK\"}";

            } catch (Exception e) {
                // В случае ошибки логируем в БД и возвращаем клиенту ошибку
                if (dbConn != null) {
                    Logger.logEmail(dbConn,
                            // Здесь можно лучше сохранять apiKey/email/subject из запроса
                            "unknown", "unknown", "unknown",
                            "ERROR",
                            request.ip(),
                            e.getMessage());
                }

                e.printStackTrace();
                response.status(500);
                return "{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}";

            } finally {
                // Удаляем временные файлы
                for (File file : tempFiles) {
                    try {
                        Files.deleteIfExists(file.toPath());
                    } catch (IOException ex) {
                        System.err.println("⚠️ Не удалось удалить файл: " + file.getName());
                    }
                }
                // Закрываем соединение с БД
                if (dbConn != null) try { dbConn.close(); } catch (SQLException ignored) {}
            }
        });

        System.out.println("🚀 Сервер запущен. Отправляйте POST-запросы на: http://localhost:5004/webhook");
    }

    /**
     * Устанавливает соединение с базой данных Postgres
     */
    private static Connection connectToDatabase() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    /**
     * Получает SMTP настройки пользователя по apiKey из таблицы polzovateli
     */
    private static SmtpConfig getSmtpConfigByApiKey(Connection conn, String apiKey) throws SQLException {
        String sql = "SELECT email, smtpport, smtphost, smtppassword, smtpsecure FROM public.polzovateli WHERE api_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, apiKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String email = rs.getString("email");
                    int port = rs.getInt("smtpport");
                    String host = rs.getString("smtphost");
                    String password = rs.getString("smtppassword");
                    boolean secure = rs.getBoolean("smtpsecure");
                    return new SmtpConfig(host, port, email, password, secure);
                }
            }
        }
        return null;
    }

    /**
     * Класс для хранения SMTP конфигурации
     */
    private static class SmtpConfig {
        public final String host;
        public final int port;
        public final String from;
        public final String password;
        public final boolean secure;

        public SmtpConfig(String host, int port, String from, String password, boolean secure) {
            this.host = host;
            this.port = port;
            this.from = from;
            this.password = password;
            this.secure = secure;
        }
    }

    /**
     * Вспомогательный класс для логирования событий отправки в таблицу email_logs
     */
    static class Logger {
        public static void logEmail(Connection conn, String apiKey, String to, String subject, String status, String ip, String errorMessage) {
            String sql = "INSERT INTO public.email_logs (log_time, api_key, recipient_email, subject, status, client_ip, error_message) VALUES (now(), ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, apiKey);
                ps.setString(2, to);
                ps.setString(3, subject);
                ps.setString(4, status);
                ps.setString(5, ip);
                ps.setString(6, errorMessage);
                ps.executeUpdate();
            } catch (SQLException e) {
                System.err.println("⚠️ Ошибка записи лога: " + e.getMessage());
            }
        }
    }
}
