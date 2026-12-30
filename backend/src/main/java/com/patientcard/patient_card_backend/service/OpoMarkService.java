package com.patientcard.patient_card_backend.service;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * 其他占床手动标记。其他人员科室与床位均为重症医学科，数据上与 ICU 患者无法区分，
 * 由医护在病人卡片页手动标记。标记绑患者（patientId）不绑床：患者离科后标记自然失效，
 * 新患者住进同一张床不会被误标；presetBeds 只是常用床预设，打开标记模式时预勾当前患者。
 * 标记存自有集合，不改 patient 原始记录。日常操作，不设口令，记录操作人与时间。
 */
@Service
public class OpoMarkService {
    static final String COLLECTION = "patientCardOpoMarks";
    private static final int MAX_PRESET_BEDS = 100;
    private static final int MAX_MARKS = 200;

    private final MongoTemplate mongo;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection = "patient";
    /** 服务端校验标记患者为本科在科；Spring 注入默认开启 */
    @Value("${opo.validate-patients:true}")
    private boolean validatePatients;

    public OpoMarkService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    /** 读取某科室的预设常用床与标记；无文档时返回 revision=0 的空结构。 */
    public Document read(String dept) {
        Document doc = mongo.findOne(
                Query.query(Criteria.where("_id").is("dept:" + DepartmentGroupMappingService.deptCode(dept))),
                Document.class, COLLECTION);
        if (doc == null) {
            return new Document("revision", 0L)
                    .append("presetBeds", new ArrayList<>())
                    .append("marks", new ArrayList<>());
        }
        if (!(doc.get("presetBeds") instanceof List)) doc.put("presetBeds", new ArrayList<>());
        if (!(doc.get("marks") instanceof List)) doc.put("marks", new ArrayList<>());
        if (!(doc.get("revision") instanceof Number)) doc.put("revision", 0L);
        return doc;
    }

    /** 当前标记的患者 id 集合（是否生效由调用方与在科患者求交集决定）。 */
    public Set<String> markedPatientIds(String dept) {
        return new LinkedHashSet<>(marksByPatientId(dept).keySet());
    }

    /** 标记明细（patientId → 标记行），供调用方按 hisPid+入科时间核对是否同一住院段。 */
    public Map<String, Document> marksByPatientId(String dept) {
        Map<String, Document> byId = new LinkedHashMap<>();
        Object rows = read(dept).get("marks");
        if (rows instanceof List) {
            for (Object row : (List<?>) rows) {
                if (row instanceof Document) {
                    String patientId = ((Document) row).getString("patientId");
                    if (patientId != null && !patientId.trim().isEmpty()) {
                        byId.put(patientId.trim(), (Document) row);
                    }
                }
            }
        }
        return byId;
    }

    /**
     * 标记是否对当前住院段生效：绑 hisPid + 入科时间，患者离科再入科（入科时间变化）
     * 旧标记不自动生效，须重新确认。旧数据缺 hisPid/入科时间时兼容放行（仅绑患者）。
     */
    public static boolean markAppliesTo(Document mark, String hisPid, Date admissionTime) {
        if (mark == null) return false;
        String markHisPid = mark.getString("hisPid");
        if (markHisPid != null && !markHisPid.trim().isEmpty()
                && (hisPid == null || !markHisPid.trim().equals(hisPid.trim()))) return false;
        Date markAdmission = mark.getDate("admissionTime");
        if (markAdmission != null && admissionTime != null
                && Math.abs(markAdmission.getTime() - admissionTime.getTime()) > 1000L) return false;
        return true;
    }

    public static List<String> validatePresetBeds(List<String> input) {
        if (input == null) return new ArrayList<>();
        if (input.size() > MAX_PRESET_BEDS) throw new IllegalArgumentException("其他常用床最多" + MAX_PRESET_BEDS + "张");
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String raw : input) {
            String bed = raw == null ? "" : raw.trim();
            if (bed.isEmpty() || bed.length() > 32) throw new IllegalArgumentException("其他常用床床号无效");
            if (seen.add(bed)) result.add(bed);
        }
        return result;
    }

    /**
     * 校验并规范化标记。markedAt 缺失时由服务端补当前时间；已有的标记时间原样保留，
     * 避免每次保存都刷新标记时间。markedBy 缺失时用本次操作人。
     */
    public static List<Document> validateMarks(List<Map<String, String>> input, String operator) {
        if (input == null) return new ArrayList<>();
        if (input.size() > MAX_MARKS) throw new IllegalArgumentException("其他标记最多" + MAX_MARKS + "条");
        String op = operator == null ? "" : operator.trim();
        if (op.length() > 64) throw new IllegalArgumentException("操作人名称过长");
        List<Document> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, String> row : input) {
            if (row == null) throw new IllegalArgumentException("其他标记行无效");
            String patientId = trim(row.get("patientId"));
            String hisPid = trim(row.get("hisPid"));
            String bed = trim(row.get("bed"));
            String markedBy = trim(row.get("markedBy"));
            if (patientId.isEmpty() || patientId.length() > 128) throw new IllegalArgumentException("其他标记患者无效");
            if (hisPid.length() > 128 || bed.length() > 32 || markedBy.length() > 64)
                throw new IllegalArgumentException("其他标记内容过长");
            if (!seen.add(patientId)) continue;
            result.add(new Document("patientId", patientId)
                    .append("hisPid", hisPid.isEmpty() ? null : hisPid)
                    .append("bed", bed.isEmpty() ? null : bed)
                    .append("admissionTime", parseOptionalDate(
                            row.get("admissionTime") != null ? row.get("admissionTime") : row.get("icuAdmissionTime")))
                    .append("markedAt", parseMarkedAt(row.get("markedAt")))
                    .append("markedBy", markedBy.isEmpty() ? (op.isEmpty() ? null : op) : markedBy));
        }
        return result;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static Date parseOptionalDate(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            return Date.from(Instant.parse(raw.trim()));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Date parseMarkedAt(String raw) {
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return Date.from(Instant.parse(raw.trim()));
            } catch (Exception ignored) {
                // 无法解析的旧标记时间按本次保存时间计，不阻断保存
            }
        }
        return new Date();
    }

    /** 全量保存预设与标记（乐观锁）。返回新 revision。 */
    public long save(String dept, long revision, List<String> presetBeds,
                     List<Map<String, String>> marks, String operator) {
        return saveScoped(dept, revision, presetBeds, marks, operator, null);
    }

    /**
     * 分开保存：scope=marks 只改标记、保留预设；scope=preset 只改预设、保留标记；
     * scope 为空为全量保存，两部分都必须给出（null 视为请求不完整，不清空）。
     * markedAt 一律服务端时间：同一住院段的已有标记保留原时间，新标记用当前时间，
     * 客户端传入的时间不采信。operator 来自宿主账号消息、未经服务端鉴权，不作可信操作人落库。
     */
    public long saveScoped(String dept, long revision, List<String> presetBeds,
                           List<Map<String, String>> marks, String operator, String scope) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        String id = "dept:" + deptCode;
        String mode = scope == null ? "all" : scope.trim();
        if (!mode.equals("all") && !mode.equals("marks") && !mode.equals("preset")) {
            throw new IllegalArgumentException("保存范围无效");
        }
        if (revision < 0) throw new IllegalArgumentException("版本号无效");
        Document existing = read(deptCode);
        List<String> beds;
        List<Document> rows;
        if (mode.equals("preset")) {
            if (presetBeds == null) throw new IllegalArgumentException("常用床数据缺失，未保存");
            beds = validatePresetBeds(presetBeds);
            rows = existingMarks(existing);
        } else if (mode.equals("marks")) {
            if (marks == null) throw new IllegalArgumentException("标记数据缺失，未保存");
            beds = existingPresetBeds(existing);
            rows = prepareMarks(deptCode, marks, existing);
        } else {
            if (presetBeds == null || marks == null) {
                throw new IllegalArgumentException("保存内容不完整，未清空原有标记");
            }
            beds = validatePresetBeds(presetBeds);
            rows = prepareMarks(deptCode, marks, existing);
        }
        if (revision == 0) {
            try {
                mongo.insert(new Document("_id", id).append("revision", 1L)
                        .append("presetBeds", beds).append("marks", rows), COLLECTION);
            } catch (DuplicateKeyException e) {
                throw new ConcurrentModificationException("其他标记已被其他人修改，请重新打开后再保存");
            }
            return 1L;
        }
        Query q = Query.query(Criteria.where("_id").is(id).and("revision").is(revision));
        long matched = mongo.updateFirst(q, new Update()
                .set("presetBeds", beds).set("marks", rows).inc("revision", 1), COLLECTION).getMatchedCount();
        if (matched == 0) throw new ConcurrentModificationException("其他标记已被其他人修改，请重新打开后再保存");
        return revision + 1;
    }

    private List<String> existingPresetBeds(Document existing) {
        List<String> beds = new ArrayList<>();
        Object raw = existing.get("presetBeds");
        if (raw instanceof List) {
            for (Object b : (List<?>) raw) if (b != null) beds.add(String.valueOf(b));
        }
        return beds;
    }

    private List<Document> existingMarks(Document existing) {
        List<Document> rows = new ArrayList<>();
        Object raw = existing.get("marks");
        if (raw instanceof List) {
            for (Object row : (List<?>) raw) if (row instanceof Document) rows.add((Document) row);
        }
        return rows;
    }

    private List<Document> prepareMarks(String deptCode, List<Map<String, String>> marks, Document existing) {
        List<Document> rows = validateMarks(marks, null);
        Map<String, Document> oldById = new HashMap<>();
        for (Document old : existingMarks(existing)) {
            String pid = old.getString("patientId");
            if (pid != null) oldById.put(pid.trim(), old);
        }
        if (validatePatients && !rows.isEmpty()) {
            bindToCurrentPatients(deptCode, rows);
        }
        Date now = new Date();
        for (Document row : rows) {
            Document old = oldById.get(row.getString("patientId"));
            boolean sameEpisode = old != null && markAppliesTo(old,
                    row.getString("hisPid"), row.getDate("admissionTime"))
                    && (old.getDate("admissionTime") == null || row.getDate("admissionTime") != null);
            if (sameEpisode && old.getDate("markedAt") != null) {
                row.put("markedAt", old.getDate("markedAt"));
                row.put("markedBy", old.getString("markedBy"));
                if (row.getDate("admissionTime") == null) {
                    row.put("admissionTime", old.getDate("admissionTime"));
                }
            } else {
                row.put("markedAt", now);
                row.put("markedBy", null);
            }
        }
        return rows;
    }

    /** 校验标记患者确为本科在科，并以服务端患者记录回填 hisPid/床号/入科时间。 */
    private void bindToCurrentPatients(String deptCode, List<Document> rows) {
        List<Object> idCandidates = new ArrayList<>();
        for (Document row : rows) {
            String pid = row.getString("patientId");
            idCandidates.add(pid);
            if (ObjectId.isValid(pid)) idCandidates.add(new ObjectId(pid));
        }
        Query q = new Query(Criteria.where("deptCode").is(deptCode)
                .and("status").is("admitted")
                .and("_id").in(idCandidates));
        List<Document> docs = mongo.find(q, Document.class,
                patientCollection == null || patientCollection.trim().isEmpty() ? "patient" : patientCollection);
        Map<String, Document> byId = new HashMap<>();
        if (docs != null) {
            for (Document doc : docs) {
                Object rawId = doc.get("_id");
                if (rawId != null) byId.put(String.valueOf(rawId), doc);
            }
        }
        for (Document row : rows) {
            Document patient = byId.get(row.getString("patientId"));
            if (patient == null) {
                throw new IllegalArgumentException("所选患者不在本科在科名单中，请刷新后重新标记");
            }
            String hisPid = patient.getString("hisPid");
            String claimed = row.getString("hisPid");
            if (claimed != null && hisPid != null && !claimed.equals(hisPid.trim())) {
                throw new IllegalArgumentException("所选患者信息已变化，请刷新后重新标记");
            }
            row.put("hisPid", hisPid == null || hisPid.trim().isEmpty() ? claimed : hisPid.trim());
            String bed = patient.getString("hisBed");
            if (bed != null && !bed.trim().isEmpty()) row.put("bed", bed.trim());
            Date admission = patient.getDate("icuAdmissionTime");
            if (admission != null) row.put("admissionTime", admission);
        }
    }
}
