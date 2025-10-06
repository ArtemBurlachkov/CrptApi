package ru.selsup;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Класс для работы с API Честного знака (ГИС МТ)
 * Thread-safe с поддержкой ограничения количества запросов к API
 */
public class CrptApi {

    private final TimeUnit timeUnit;
    private final int requestLimit;
    private final Semaphore semaphore;
    private final ReentrantLock lock;
    private LocalDateTime lastResetTime;
    private int requestCount;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    /**
     * Конструктор класса CrptApi
     * @param timeUnit промежуток времени для ограничения запросов
     * @param requestLimit максимальное количество запросов в указанном промежутке времени
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit) {
        // https://markirovka.crpt.ru/api/v3 Базовые адреса демонстрационного контура ГИС МТ
        this(timeUnit, requestLimit, "https://markirovka.crpt.ru/api/v3");
    }

    /**
     * Конструктор с возможностью указания базового URL
     * @param timeUnit промежуток времени для ограничения запросов
     * @param requestLimit максимальное количество запросов в указанном промежутке времени
     * @param baseUrl базовый URL API
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit, String baseUrl) {
        if (requestLimit <= 0) {
            throw new IllegalArgumentException("requestLimit must be positive");
        }

        this.timeUnit = timeUnit;
        this.requestLimit = requestLimit;
        this.semaphore = new Semaphore(requestLimit);
        this.lock = new ReentrantLock();
        this.lastResetTime = LocalDateTime.now();
        this.requestCount = 0;

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .version(HttpClient.Version.HTTP_1_1)
                .build();

        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        this.objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);

        this.baseUrl = baseUrl;
    }

    /**
     * Заглушка аутентификации - для реальной работы требуется регистрация в ГИС МТ
     * и получение сертификата УКЭП в аккредитованном Удостоверяющем Центре
     */
    public String authenticate() {
        System.out.println("   РЕЖИМ ДЕМО: Используется заглушка аутентификации");
        System.out.println("   ДЛЯ РЕАЛЬНОЙ РАБОТЫ НЕОБХОДИМЫ:");
        System.out.println("   1. Сертификат УКЭП из аккредитованного УЦ");
        System.out.println("   2. Регистрация в ГИС МТ");
        System.out.println("   3. Активация сертификата в ЛК");

        return "demo_token_" + System.currentTimeMillis();
    }

    /**
     * Создание документа для ввода в оборот товара, произведенного в РФ
     * @param document объект документа
     * @param signature подпись документа в формате Base64
     * @param token аутентификационный токен
     * @param productGroup товарная группа (см. справочник товарных групп)
     * @return результат создания документа
     */
    public ApiResponse createDocument(Document document, String signature, String token, String productGroup) {
        try {
            // Ограничение количества запросов
            acquirePermission();

            // Проверка поддерживаемого формата
            DocumentFormat format = document.getDocType().getFormat();
            if (format != DocumentFormat.JSON) {
                System.out.println("   ФОРМАТ НЕ ПОДДЕРЖИВАЕТСЯ: " + format);
                System.out.println("   Используется JSON формат вместо " + format);
            }

            // Формирование запроса согласно API документации
            HttpRequest request = buildCreateDocumentRequest(document, signature, token, productGroup);

            // Логирование запроса в требуемом формате
            logRequest(request, document, productGroup, signature, token);

            // Выполнение запроса
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            // Логирование ответа
            logResponse(response);

            // Обработка ответа
            return processResponse(response);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Request interrupted: " + e.getMessage());
            return new ApiResponse(false, "Request was interrupted: " + e.getMessage(), null, "INTERRUPTED");
        } catch (Exception e) {
            System.err.println("Error creating document: " + e.getMessage());
            return new ApiResponse(false, "Error creating document: " + e.getMessage(), null, "CLIENT_ERROR");
        } finally {
            semaphore.release();
        }
    }

    /**
     * Получение разрешения на выполнение запроса с учетом ограничений
     */
    private void acquirePermission() throws InterruptedException {
        lock.lock();
        try {
            LocalDateTime now = LocalDateTime.now();
            long timeSinceLastReset = Duration.between(lastResetTime, now).toMillis();
            long timeUnitMillis = TimeUnit.MILLISECONDS.convert(1, timeUnit);

            if (timeSinceLastReset >= timeUnitMillis) {
                // Сброс счетчика по истечении интервала
                requestCount = 0;
                lastResetTime = now;
            }

            if (requestCount >= requestLimit) {
                // Вычисление времени до сброса счетчика
                long timeToWait = timeUnitMillis - timeSinceLastReset;
                if (timeToWait > 0) {
                    lock.unlock();
                    try {
                        Thread.sleep(timeToWait);
                    } finally {
                        lock.lock();
                    }
                    // После ожидания сбрасываем счетчик
                    requestCount = 0;
                    lastResetTime = LocalDateTime.now();
                }
            }

            requestCount++;
        } finally {
            lock.unlock();
        }

        semaphore.acquire();
    }

    /**
     * Формирование HTTP запроса для создания документа согласно API
     */
    private HttpRequest buildCreateDocumentRequest(Document document, String signature,
                                                   String token, String productGroup)
            throws JsonProcessingException {

        // Всегда используем JSON формат для сериализации
        String documentContent = objectMapper.writeValueAsString(document);
        String documentBase64 = Base64.getEncoder().encodeToString(documentContent.getBytes());

        // Используем JSON формат для document_format, даже если тип документа предполагает другой формат
        // Это упрощенная реализация - в будущем можно добавить поддержку других форматов
        CreateDocumentRequest apiRequest = new CreateDocumentRequest(
                DocumentFormat.JSON.getApiValue(), // Всегда JSON для упрощения
                documentBase64,
                document.getDocType().getApiValue(),
                signature
        );

        String requestBody = objectMapper.writeValueAsString(apiRequest);

        // Построение URL для создания документа с параметром pg
        String url = baseUrl + "/lk/documents/create?pg=" + productGroup;

        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofSeconds(30))
                .build();
    }

    /**
     * Логирование запроса
     */
    private void logRequest(HttpRequest request, Document document, String productGroup,
                            String signature, String token) {
        try {
            // Сериализация документа в JSON
            String documentContent = objectMapper.writeValueAsString(document);

            // Кодирование документа в Base64
            String documentBase64 = Base64.getEncoder().encodeToString(documentContent.getBytes());

            // Создание объекта запроса для форматированного вывода
            CreateDocumentRequest apiRequest = new CreateDocumentRequest(
                    "MANUAL",
                    documentBase64,
                    document.getDocType().getApiValue(),
                    signature
            );

            String requestBody = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(apiRequest);

            System.out.println("=== ФОРМАТ ЗАПРОСА API ===");
            System.out.println("POST " + baseUrl + "/lk/documents/create?pg=" + productGroup);
            System.out.println("Authorization: Bearer " + token);
            System.out.println("Content-Type: application/json");
            System.out.println();
            System.out.println(requestBody);
            System.out.println("===========================");

        } catch (JsonProcessingException e) {
            System.err.println("Error formatting request for logging: " + e.getMessage());

            // Fallback: базовое логирование
            System.out.println("=== DOCUMENT REQUEST (FALLBACK) ===");
            System.out.println("URL: " + request.uri());
            System.out.println("Method: " + request.method());
            System.out.println("Product Group: " + productGroup);
            System.out.println("===================");
        }
    }

    /**
     * Логирование ответа
     */
    private void logResponse(HttpResponse<String> response) {
        System.out.println("=== DOCUMENT RESPONSE ===");
        System.out.println("Status Code: " + response.statusCode());
        System.out.println("Body: " + response.body());
        System.out.println("====================");
    }

    /**
     * Обработка ответа от API
     */
    private ApiResponse processResponse(HttpResponse<String> response) {
        try {
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                // Успешный ответ
                DocumentResponse docResponse = objectMapper.readValue(response.body(), DocumentResponse.class);
                return new ApiResponse(true, "Document created successfully", docResponse, null);
            } else {
                // Ошибка API
                String errorCode = "HTTP_" + response.statusCode();
                String errorMessage = response.body();

                try {
                    ErrorResponse errorResponse = objectMapper.readValue(response.body(), ErrorResponse.class);
                    errorCode = errorResponse.getCode();
                    errorMessage = errorResponse.getErrorMessage();
                } catch (JsonProcessingException e) {
                    // Если не удалось распарсить ошибку, используем сырой ответ
                }

                return new ApiResponse(false, errorMessage, null, errorCode);
            }
        } catch (JsonProcessingException e) {
            return new ApiResponse(false, "Error parsing response: " + e.getMessage(), null, "PARSE_ERROR");
        }
    }

    // ==================== ВНУТРЕННИЕ КЛАССЫ ДЛЯ МОДЕЛЕЙ ДАННЫХ ====================

    /**
     * Типы документов согласно API
     */
    public enum DocumentType {
        LP_INTRODUCE_GOODS("LP_INTRODUCE_GOODS", DocumentFormat.JSON),
        LP_SHIP_GOODS("LP_SHIP_GOODS", DocumentFormat.JSON),
        LP_ACCEPT_GOODS("LP_ACCEPT_GOODS", DocumentFormat.JSON),
        LP_RETURN_GOODS("LP_RETURN_GOODS", DocumentFormat.JSON),

        // Пример для будущих форматов - можно легко добавить
        LP_INTRODUCE_GOODS_CSV("LP_INTRODUCE_GOODS", DocumentFormat.CSV),
        LP_INTRODUCE_GOODS_XML("LP_INTRODUCE_GOODS", DocumentFormat.XML);

        private final String apiValue;
        private final DocumentFormat format;

        DocumentType(String apiValue, DocumentFormat format) {
            this.apiValue = apiValue;
            this.format = format;
        }

        /**
         * Получить значение для API
         */
        public String getApiValue() {
            return apiValue;
        }

        /**
         * Получить формат документа
         */
        public DocumentFormat getFormat() {
            return format;
        }
    }

    /**
     * Поддерживаемые форматы документов
     */
    public enum DocumentFormat {
        JSON("MANUAL"),
        CSV("CSV"),
        XML("XML");

        private final String apiValue;

        DocumentFormat(String apiValue) {
            this.apiValue = apiValue;
        }

        public String getApiValue() {
            return apiValue;
        }
    }

    /**
     * Товарные группы
     */
    public static class ProductGroups {
        public static final String CLOTHES = "lp";
        public static final String SHOES = "shoes";
        public static final String TOBACCO = "tobacco";
        public static final String PERFUMERY = "perfume";
        public static final String TIRES = "tires";
        public static final String ELECTRONICS = "photo";
        public static final String MILK = "milk";
        public static final String WATER = "water";
    }

    /**
     * Запрос на создание документа
     */
    public static class CreateDocumentRequest {
        private final String document_format;
        private final String product_document;
        private final String type;
        private final String signature;

        public CreateDocumentRequest(String document_format, String product_document,
                                     String type, String signature) {
            this.document_format = document_format;
            this.product_document = product_document;
            this.type = type;
            this.signature = signature;
        }

        public String getDocument_format() { return document_format; }
        public String getProduct_document() { return product_document; }
        public String getType() { return type; }
        public String getSignature() { return signature; }
    }

    /**
     * Документ для ввода в оборот товара, произведенного в РФ
     */
    public static class Document {
        private Description description;
        private String docId;
        private String docStatus;
        private DocumentType docType;
        private boolean importRequest;
        private String ownerInn;
        private String participantInn;
        private String producerInn;
        private String productionDate;
        private String productionType;
        private List<Product> products;
        private String regDate;
        private String regNumber;

        // Конструкторы, геттеры и сеттеры
        public Document() {}
        public Document(Description description, String docId, String docStatus, DocumentType docType,
                        boolean importRequest, String ownerInn, String participantInn,
                        String producerInn, String productionDate, String productionType,
                        List<Product> products, String regDate, String regNumber) {
            this.description = description;
            this.docId = docId;
            this.docStatus = docStatus;
            this.docType = docType;
            this.importRequest = importRequest;
            this.ownerInn = ownerInn;
            this.participantInn = participantInn;
            this.producerInn = producerInn;
            this.productionDate = productionDate;
            this.productionType = productionType;
            this.products = products;
            this.regDate = regDate;
            this.regNumber = regNumber;
        }

        public Description getDescription() { return description; }
        public void setDescription(Description description) { this.description = description; }
        public String getDocId() { return docId; }
        public void setDocId(String docId) { this.docId = docId; }
        public String getDocStatus() { return docStatus; }
        public void setDocStatus(String docStatus) { this.docStatus = docStatus; }
        public DocumentType getDocType() { return docType; }
        public void setDocType(DocumentType docType) { this.docType = docType; }
        public boolean isImportRequest() { return importRequest; }
        public void setImportRequest(boolean importRequest) { this.importRequest = importRequest; }
        public String getOwnerInn() { return ownerInn; }
        public void setOwnerInn(String ownerInn) { this.ownerInn = ownerInn; }
        public String getParticipantInn() { return participantInn; }
        public void setParticipantInn(String participantInn) { this.participantInn = participantInn; }
        public String getProducerInn() { return producerInn; }
        public void setProducerInn(String producerInn) { this.producerInn = producerInn; }
        public String getProductionDate() { return productionDate; }
        public void setProductionDate(String productionDate) { this.productionDate = productionDate; }
        public String getProductionType() { return productionType; }
        public void setProductionType(String productionType) { this.productionType = productionType; }
        public List<Product> getProducts() { return products; }
        public void setProducts(List<Product> products) { this.products = products; }
        public String getRegDate() { return regDate; }
        public void setRegDate(String regDate) { this.regDate = regDate; }
        public String getRegNumber() { return regNumber; }
        public void setRegNumber(String regNumber) { this.regNumber = regNumber; }
    }

    public static class Description {
        private String participantInn;
        public Description() {}
        public Description(String participantInn) { this.participantInn = participantInn; }
        public String getParticipantInn() { return participantInn; }
        public void setParticipantInn(String participantInn) { this.participantInn = participantInn; }
    }

    public static class Product {
        private String certificateDocument;
        private String certificateDocumentDate;
        private String certificateDocumentNumber;
        private String ownerInn;
        private String producerInn;
        private String productionDate;
        private String tnvedCode;
        private String uitCode;
        private String uituCode;

        public Product() {}
        public Product(String certificateDocument, String certificateDocumentDate,
                       String certificateDocumentNumber, String ownerInn, String producerInn,
                       String productionDate, String tnvedCode, String uitCode, String uituCode) {
            this.certificateDocument = certificateDocument;
            this.certificateDocumentDate = certificateDocumentDate;
            this.certificateDocumentNumber = certificateDocumentNumber;
            this.ownerInn = ownerInn;
            this.producerInn = producerInn;
            this.productionDate = productionDate;
            this.tnvedCode = tnvedCode;
            this.uitCode = uitCode;
            this.uituCode = uituCode;
        }

        // Геттеры и сеттеры
        public String getCertificateDocument() { return certificateDocument; }
        public void setCertificateDocument(String certificateDocument) { this.certificateDocument = certificateDocument; }
        public String getCertificateDocumentDate() { return certificateDocumentDate; }
        public void setCertificateDocumentDate(String certificateDocumentDate) { this.certificateDocumentDate = certificateDocumentDate; }
        public String getCertificateDocumentNumber() { return certificateDocumentNumber; }
        public void setCertificateDocumentNumber(String certificateDocumentNumber) { this.certificateDocumentNumber = certificateDocumentNumber; }
        public String getOwnerInn() { return ownerInn; }
        public void setOwnerInn(String ownerInn) { this.ownerInn = ownerInn; }
        public String getProducerInn() { return producerInn; }
        public void setProducerInn(String producerInn) { this.producerInn = producerInn; }
        public String getProductionDate() { return productionDate; }
        public void setProductionDate(String productionDate) { this.productionDate = productionDate; }
        public String getTnvedCode() { return tnvedCode; }
        public void setTnvedCode(String tnvedCode) { this.tnvedCode = tnvedCode; }
        public String getUitCode() { return uitCode; }
        public void setUitCode(String uitCode) { this.uitCode = uitCode; }
        public String getUituCode() { return uituCode; }
        public void setUituCode(String uituCode) { this.uituCode = uituCode; }
    }

    public static class DocumentResponse {
        private String value;
        public DocumentResponse() {}
        public DocumentResponse(String value) { this.value = value; }
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }

    public static class ErrorResponse {
        private String code;
        private String errorMessage;
        private String description;
        public ErrorResponse() {}
        public ErrorResponse(String code, String errorMessage, String description) {
            this.code = code;
            this.errorMessage = errorMessage;
            this.description = description;
        }
        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getErrorMessage() { return errorMessage; }
        public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
    }

    public static class ApiResponse {
        private final boolean success;
        private final String message;
        private final DocumentResponse data;
        private final String errorCode;

        public ApiResponse(boolean success, String message, DocumentResponse data, String errorCode) {
            this.success = success;
            this.message = message;
            this.data = data;
            this.errorCode = errorCode;
        }

        public boolean isSuccess() { return success; }
        public String getMessage() { return message; }
        public DocumentResponse getData() { return data; }
        public String getErrorCode() { return errorCode; }

        @Override
        public String toString() {
            return "ApiResponse{" +
                    "success=" + success +
                    ", message='" + message + '\'' +
                    ", data=" + data +
                    ", errorCode='" + errorCode + '\'' +
                    '}';
        }
    }

    /**
     * Демонстрация работы с ограничителем запросов
     */
    public static void main(String[] args) throws Exception {
        System.out.println("=== ДЕМОНСТРАЦИЯ CrptApi С ОГРАНИЧИТЕЛЕМ ЗАПРОСОВ ===");

        // Создаем API с ограничением: 3 запроса в секунду (демо-режим)
        CrptApi api = new CrptApi(TimeUnit.SECONDS, 3);

        // Заглушка аутентификации
        String token = api.authenticate();

        // ВИЗУАЛИЗАЦИЯ: создаем один документ для демонстрации формата запроса
        System.out.println("\n=== ВИЗУАЛИЗАЦИЯ СОЗДАНИЯ ДОКУМЕНТА ===");
        Document demoDocument = createTestDocument("DEMO_VISUALIZATION");
        String demoSignature = "demo_signature_base64_encoded";

        // Используем JSON формат
        demoDocument.setDocType(DocumentType.LP_INTRODUCE_GOODS);

        // Вызываем реальный метод createDocument для визуализации
        ApiResponse demoResponse = api.createDocument(
                demoDocument,
                demoSignature,
                token,
                ProductGroups.CLOTHES
        );

        System.out.println("Результат создания документа: " +
                (demoResponse.isSuccess() ? "УСПЕХ" : "ОШИБКА: " + demoResponse.getMessage()));
        System.out.println("================================\n");

        // Демонстрация ограничителя запросов
        System.out.println("\n=== ДЕМОНСТРАЦИЯ ОГРАНИЧИТЕЛЯ ЗАПРОСОВ ===");

        ExecutorService executor = Executors.newFixedThreadPool(5);
        List<Future<ApiResponse>> futures = new ArrayList<>();

        System.out.println("Отправка 10 запросов с ограничением 3/секунду:");

        for (int i = 1; i <= 10; i++) {
            final int requestNum = i;
            Future<ApiResponse> future = executor.submit(() -> {
                Document doc = createTestDocument("DOC_" + requestNum);

                // Используем только JSON формат
                doc.setDocType(DocumentType.LP_INTRODUCE_GOODS);

                ApiResponse response = api.createDocument(
                        doc,
                        "demo_signature_" + requestNum,
                        token,
                        ProductGroups.CLOTHES
                );

                System.out.printf("Запрос %d: %s%n", requestNum,
                        response.isSuccess() ? "УСПЕХ" : "ОШИБКА: " + response.getMessage());

                return response;
            });
            futures.add(future);

            // Небольшая задержка между созданием запросов
            Thread.sleep(100);
        }

        // Ожидаем завершения
        for (Future<ApiResponse> future : futures) {
            try {
                future.get(30, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                System.out.println("Таймаут ожидания запроса");
            }
        }

        executor.shutdown();
        System.out.println("\n=== ДЕМОНСТРАЦИЯ ЗАВЕРШЕНА ===");
    }

    private static Document createTestDocument(String suffix) {
        Description description = new Description("7712345678");

        List<Product> products = new ArrayList<>();
        Product product = new Product();
        product.setCertificateDocument("CONFORMITY_CERTIFICATE");
        product.setCertificateDocumentDate("2024-01-15");
        product.setCertificateDocumentNumber("CERT-001-2024");
        product.setOwnerInn("7712345678");
        product.setProducerInn("7709876543");
        product.setProductionDate("2024-01-10");
        product.setTnvedCode("6203420000");
        product.setUitCode("010460000000001921ABC123DEF456");
        products.add(product);

        Document document = new Document();
        document.setDescription(description);
        document.setDocId("DOC-" + System.currentTimeMillis() + "_" + suffix);
        document.setDocStatus("IN_PROGRESS");
        document.setDocType(DocumentType.LP_INTRODUCE_GOODS);
        document.setImportRequest(false);
        document.setOwnerInn("7712345678");
        document.setParticipantInn("7712345678");
        document.setProducerInn("7709876543");
        document.setProductionDate("2024-01-10");
        document.setProductionType("OWN_PRODUCTION");
        document.setProducts(products);
        document.setRegDate("2024-01-20");
        document.setRegNumber("REG-" + System.currentTimeMillis());

        return document;
    }
}