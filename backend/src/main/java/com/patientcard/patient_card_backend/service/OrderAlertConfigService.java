package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.OrderAlertKeywordConfig;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class OrderAlertConfigService {

    static final int MAX_ITEMS = 200;
    static final int MAX_TEXT_LENGTH = 100;
    private static final Pattern DEPT_CODE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final String CONFIG_DOC_ID = "config";

    private final MongoTemplate mongoTemplate;

    public OrderAlertConfigService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    public List<OrderAlertKeywordConfig> getByDeptCode(String deptCode) {
        String collectionName = getCollectionName(deptCode);
        if (!mongoTemplate.collectionExists(collectionName)) {
            return new ArrayList<>();
        }
        // 新格式：单文档 {_id:"config", items:[...]}；旧格式多文档仍可读（兼容存量）。
        Document doc = mongoTemplate.findOne(
                Query.query(Criteria.where("_id").is(CONFIG_DOC_ID)), Document.class, collectionName);
        if (doc != null && doc.get("items") instanceof List) {
            List<OrderAlertKeywordConfig> out = new ArrayList<>();
            for (Object raw : (List<?>) doc.get("items")) {
                if (!(raw instanceof Document)) continue;
                Document item = (Document) raw;
                OrderAlertKeywordConfig config = new OrderAlertKeywordConfig();
                config.setKeyword(item.getString("keyword"));
                config.setLabel(item.getString("label"));
                config.setEnabled(item.getBoolean("enabled", true));
                Number sort = item.get("sortOrder", Number.class);
                config.setSortOrder(sort == null ? null : sort.intValue());
                out.add(config);
            }
            return sorted(out);
        }
        return sorted(mongoTemplate.findAll(OrderAlertKeywordConfig.class, collectionName));
    }

    private static List<OrderAlertKeywordConfig> sorted(List<OrderAlertKeywordConfig> items) {
        return items.stream()
                .filter(item -> item.getKeyword() != null && !item.getKeyword().trim().isEmpty())
                .sorted(Comparator.comparing(item -> item.getSortOrder() == null ? Integer.MAX_VALUE : item.getSortOrder()))
                .collect(Collectors.toList());
    }

    public List<OrderAlertKeywordConfig> saveByDeptCode(String deptCode, List<OrderAlertKeywordConfig> configs) {
        String collectionName = getCollectionName(deptCode);
        List<OrderAlertKeywordConfig> sanitized = sanitize(configs);

        // 不再 dropCollection：upsert 单个配置文档，再清理旧格式多文档，
        // 避免删集合窗口期读到空配置、也避免误删同名集合的其它数据。
        List<Document> items = new ArrayList<>();
        for (OrderAlertKeywordConfig item : sanitized) {
            items.add(new Document("keyword", item.getKeyword())
                    .append("label", item.getLabel())
                    .append("enabled", item.getEnabled())
                    .append("sortOrder", item.getSortOrder()));
        }
        mongoTemplate.upsert(
                Query.query(Criteria.where("_id").is(CONFIG_DOC_ID)),
                new Update().set("items", items),
                collectionName);
        mongoTemplate.remove(
                Query.query(Criteria.where("_id").ne(CONFIG_DOC_ID)), collectionName);

        return sanitized;
    }

    private List<OrderAlertKeywordConfig> sanitize(List<OrderAlertKeywordConfig> configs) {
        List<OrderAlertKeywordConfig> sanitized = new ArrayList<>();
        if (configs == null) {
            return sanitized;
        }
        if (configs.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("医嘱预警配置最多 " + MAX_ITEMS + " 条");
        }

        int sort = 0;
        for (OrderAlertKeywordConfig item : configs) {
            if (item == null || item.getKeyword() == null || item.getKeyword().trim().isEmpty()) {
                continue;
            }
            String keyword = item.getKeyword().trim();
            String label = item.getLabel() == null || item.getLabel().trim().isEmpty()
                    ? keyword : item.getLabel().trim();
            if (keyword.length() > MAX_TEXT_LENGTH || label.length() > MAX_TEXT_LENGTH) {
                throw new IllegalArgumentException("医嘱预警关键字/标签单条长度不得超过 " + MAX_TEXT_LENGTH);
            }

            OrderAlertKeywordConfig clean = new OrderAlertKeywordConfig();
            clean.setKeyword(keyword);
            clean.setLabel(label);
            clean.setEnabled(item.getEnabled() == null ? true : item.getEnabled());
            clean.setSortOrder(sort++);
            sanitized.add(clean);
        }
        return sanitized;
    }

    private String getCollectionName(String deptCode) {
        String normalized = deptCode == null ? "" : deptCode.trim();
        if (!DEPT_CODE.matcher(normalized).matches()) {
            throw new IllegalArgumentException("科室编码无效");
        }
        return "order_alert_config_" + normalized;
    }
}
