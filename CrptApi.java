// CrptApi.java
import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Потокобезопасный клиент API "Честный знак" с ограничением частоты запросов.
 *
 * Поддерживает единый метод создания документов:
 *   POST /api/v3/lk/documents/create?pg=<productGroup>
 * Тело: {
 *   "product_document": "<BASE64(JSON)>",
 *   "document_format": "MANUAL",
 *   "type": "LP_INTRODUCE_GOODS",
 *   "signature": "<BASE64(detached signature)>"
 * }
 *
 * См. «Единый метод создания документов» и «Ввод в оборот. Производство РФ».
 *
 * Зависимости:
 *  - Java 11+ (HttpClient)
 *  - Gson (com.google.code.gson:gson)
 */
public class CrptApi {

    private final URI baseUri;
    private final String authHeaderValue;
    private final HttpClient httpClient;
    private final Gson gson;
    private final RateLimiter rateLimiter;

    /** Относительный путь единого метода создания документов. */
    private volatile String createDocumentPath = "/api/v3/lk/documents/create";

    /**
     * Конструктор по умолчанию: базовый prod-stand: https://ismp.crpt.ru
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit) {
        this(timeUnit, requestLimit, URI.create("https://ismp.crpt.ru"), null);
    }

    /**
     * Расширенный конструктор.
     * @param timeUnit     интервал окна лимита
     * @param requestLimit лимит запросов за один интервал
     * @param baseUri      базовый адрес API (напр. https://ismp.crpt.ru)
     * @param authHeaderValue заголовок Authorization, напр. "Bearer <token>"
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit, URI baseUri, String authHeaderValue) {
        Objects.requireNonNull(timeUnit, "timeUnit must not be null");
        if (requestLimit <= 0) throw new IllegalArgumentException("requestLimit must be > 0");
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri must not be null");
        this.authHeaderValue = authHeaderValue;

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        this.gson = new Gson();
        this.rateLimiter = new RateLimiter(timeUnit.toNanos(1), requestLimit);
    }

    /**
     * Создать документ «Ввод в оборот (Производство РФ)» через единый метод.
     *
     * @param document  модель документа LP_INTRODUCE_GOODS (будет сериализована в JSON)
     * @param signatureDetachedBase64 откреплённая подпись в Base64
     * @param productGroup товарная группа (обязательный query-параметр pg)
     * @return UUID созданного документа в ИС МП (value) как строка
     */
    public String createIntroduceGoods(Document document,
                                       String signatureDetachedBase64,
                                       ProductGroup productGroup) throws IOException, InterruptedException {
        return createIntroduceGoods(document, signatureDetachedBase64,
                productGroup != null ? productGroup.code : null);
    }

    /**
     * Перегрузка, если нужно передать своё значение pg (например, «milk», «shoes» и т.п.).
     */
    public String createIntroduceGoods(Document document,
                                       String signatureDetachedBase64,
                                       String productGroupPg) throws IOException, InterruptedException {
        if (document == null) throw new IllegalArgumentException("document must not be null");
        if (signatureDetachedBase64 == null || signatureDetachedBase64.isEmpty()) {
            throw new IllegalArgumentException("signature must not be null or empty");
        }
        if (productGroupPg == null || productGroupPg.isBlank()) {
            throw new IllegalArgumentException("productGroup (pg) must not be null/blank");
        }

        // Блокирующий rate-limit
        rateLimiter.acquire();

        // Сериализуем документ и кодируем в Base64 как требует единый метод
        String jsonDoc = gson.toJson(document);
        String productDocumentBase64 = Base64.getEncoder()
                .encodeToString(jsonDoc.getBytes(StandardCharsets.UTF_8));

        UnifiedCreateRequest payload = new UnifiedCreateRequest();
        payload.documentFormat = DocumentFormat.MANUAL; // JSON
        payload.productDocument = productDocumentBase64;
        payload.type = UnifiedDocType.LP_INTRODUCE_GOODS;
        payload.signature = signatureDetachedBase64;

        String body = gson.toJson(payload);

        // query param pg
        String pgParam = "pg=" + URLEncoder.encode(productGroupPg, StandardCharsets.UTF_8);
        URI uri = baseUri.resolve(createDocumentPath + "?" + pgParam);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json; charset=UTF-8")
                // Документация советует принимать разные типы (json/zip) — используем универсальный Accept
                .header("Accept", "*/*")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));

        if (authHeaderValue != null && !authHeaderValue.isBlank()) {
            builder.header("Authorization", authHeaderValue);
        }

        HttpResponse<String> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            // Ожидается {"value":"<uuid>"}
            ValueResponse vr = gson.fromJson(response.body(), ValueResponse.class);
            if (vr != null && vr.value != null && !vr.value.isBlank()) {
                return vr.value;
            }
            // если сервер вернул тело без value — вернём как есть (на усмотрение интегратора)
            return response.body();
        } else {
            throw new IOException("CRPT API error: HTTP " + status + " - " + response.body());
        }
    }

    /** Заменить относительный путь единого метода (на случай стендов/версий). */
    public void setCreateDocumentPath(String createDocumentPath) {
        if (createDocumentPath == null || createDocumentPath.isBlank()) {
            throw new IllegalArgumentException("createDocumentPath must not be null/blank");
        }
        this.createDocumentPath = createDocumentPath.startsWith("/")
                ? createDocumentPath
                : "/" + createDocumentPath;
    }

    // ============================
    // ====== INNER CLASSES =======
    // ============================

    /**
     * Скользящее окно: не более 'limit' запросов за 'windowNanos'.
     */
    private static final class RateLimiter {
        private final long windowNanos;
        private final int limit;

        private final Deque<Long> timestamps = new ArrayDeque<>();
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition notFull = lock.newCondition();

        RateLimiter(long windowNanos, int limit) {
            this.windowNanos = windowNanos;
            this.limit = limit;
        }

        void acquire() throws InterruptedException {
            long now;
            lock.lock();
            try {
                now = System.nanoTime();
                cleanup(now);

                while (timestamps.size() >= limit) {
                    long oldest = timestamps.peekFirst();
                    long waitNanos = windowNanos - (now - oldest);
                    if (waitNanos <= 0L) {
                        cleanup(System.nanoTime());
                        continue;
                    }
                    notFull.awaitNanos(waitNanos);
                    now = System.nanoTime();
                    cleanup(now);
                }
                timestamps.addLast(now);
                notFull.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private void cleanup(long now) {
            while (!timestamps.isEmpty()) {
                long oldest = timestamps.peekFirst();
                if (now - oldest >= windowNanos) {
                    timestamps.pollFirst();
                } else {
                    break;
                }
            }
        }
    }

    // ===== Модели для единого метода =====

    /** Формат документа для unified create. */
    private enum DocumentFormat {
        @SerializedName("MANUAL") MANUAL,
        @SerializedName("XML") XML,
        @SerializedName("CSV") CSV
    }

    /** Тип документа для unified create. */
    private enum UnifiedDocType {
        @SerializedName("LP_INTRODUCE_GOODS")
        LP_INTRODUCE_GOODS
    }

    /** Тело запроса /lk/documents/create. */
    private static final class UnifiedCreateRequest {
        @SerializedName("document_format")
        DocumentFormat documentFormat;

        @SerializedName("product_document")
        String productDocument;

        @SerializedName("product_group")
        String productGroup; // опц., обычно используем query ?pg=...

        @SerializedName("signature")
        String signature;

        @SerializedName("type")
        UnifiedDocType type;
    }

    /** Ответ {"value":"<uuid>"} */
    private static final class ValueResponse {
        @SerializedName("value")
        String value;
    }

    /**
     * Справочник товарных групп (pg) из документации.
     * Используется как query-параметр ?pg=<code>
     */
    public enum ProductGroup {
        CLOTHES("clothes"),
        SHOES("shoes"),
        TOBACCO("tobacco"),
        PERFUMERY("perfumery"),
        TIRES("tires"),
        ELECTRONICS("electronics"),
        PHARMA("pharma"),
        MILK("milk"),
        BICYCLE("bicycle"),
        WHEELCHAIRS("wheelchairs");

        final String code;
        ProductGroup(String code) { this.code = code; }

        @Override public String toString() { return code; }
    }

    // ===== Модель документа LP_INTRODUCE_GOODS (JSON MANUAL) =====

    /** Тип документа LP_INTRODUCE_GOODS внутри самого JSON документа. */
    public enum DocType {
        @SerializedName("LP_INTRODUCE_GOODS")
        LP_INTRODUCE_GOODS
    }

    /** Основной документ ввода в оборот (Производство РФ). */
    public static final class Document {
        @SerializedName("description")
        public Description description;

        @SerializedName("doc_id")
        public String docId;

        @SerializedName("doc_status")
        public String docStatus;

        @SerializedName("doc_type")
        public DocType docType;

        @SerializedName("importRequest")
        public Boolean importRequest;

        @SerializedName("owner_inn")
        public String ownerInn;

        @SerializedName("participant_inn")
        public String participantInn;

        @SerializedName("producer_inn")
        public String producerInn;

        /** yyyy-MM-dd */
        @SerializedName("production_date")
        public String productionDate;

        /** OWN_PRODUCTION | CONTRACT_PRODUCTION */
        @SerializedName("production_type")
        public String productionType;

        @SerializedName("products")
        public List<Product> products;

        @SerializedName("reg_date")
        public String regDate;

        @SerializedName("reg_number")
        public String regNumber;
    }

    public static final class Description {
        @SerializedName("participantInn")
        public String participantInn;

        public Description() {}
        public Description(String participantInn) { this.participantInn = participantInn; }
    }

    public static final class Product {
        @SerializedName("certificate_document")
        public String certificateDocument;

        @SerializedName("certificate_document_date")
        public String certificateDocumentDate; // yyyy-MM-dd

        @SerializedName("certificate_document_number")
        public String certificateDocumentNumber;

        @SerializedName("owner_inn")
        public String ownerInn;

        @SerializedName("producer_inn")
        public String producerInn;

        @SerializedName("production_date")
        public String productionDate; // yyyy-MM-dd

        @SerializedName("tnved_code")
        public String tnvedCode;

        @SerializedName("uit_code")
        public String uitCode;

        @SerializedName("uitu_code")
        public String uituCode;
    }
}
