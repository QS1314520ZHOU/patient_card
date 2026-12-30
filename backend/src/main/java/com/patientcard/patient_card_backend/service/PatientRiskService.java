package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.patient.Patient;
import com.patientcard.patient_card_backend.model.patient.RiskAssessment;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class PatientRiskService {
    /** 导管风险 scoreType 可配置；兼容生产库 MS 命名 */
    @Value("${risk.score-types.pipe:pipeRiskMonitorScoreMS}")
    private String pipeScoreType;
    public static final String PRESSURE = "pressureDamageScore";
    public static final String NUTRITION = "nutritionalRisk";
    private static final ZoneId HOSPITAL_ZONE = ZoneId.of("Asia/Shanghai");

    private final MongoTemplate mongoTemplate;
    private final VteAssessmentService vteAssessmentService;

    @Value("${risk.pressure.extreme-max:9}")
    private int pressureExtremeMax;
    @Value("${risk.pressure.high-max:12}")
    private int pressureHighMax;
    @Value("${risk.pressure.medium-max:14}")
    private int pressureMediumMax;
    @Value("${risk.nutrition.medium-min:3}")
    private int nutritionMediumMin;
    @Value("${risk.nutrition.high-min:5}")
    private int nutritionHighMin;
    @Value("${risk.fall.medium-min:25}")
    private int fallMediumMin;
    @Value("${risk.fall.high-min:45}")
    private int fallHighMin;
    // 跌倒评估在 score 集合中的 scoreType，按院内实际配置调整
    @Value("${risk.score-types.fall:fallRisk}")
    private String fallScoreType;
    // 压力性损伤评分类型（按优先级取第一个有记录的）：兼容生产库命名与本地 Braden
    @Value("${risk.score-types.pressure:pressureDamageScore,bradenScore,bradenNurseScore}")
    private String pressureScoreTypesRaw;
    @Value("${mongo.collections.score:score}")
    private String scoreCollection;

    public PatientRiskService(MongoTemplate mongoTemplate, VteAssessmentService vteAssessmentService) {
        this.mongoTemplate = mongoTemplate;
        this.vteAssessmentService = vteAssessmentService;
    }

    public void enrich(List<Patient> patients) {
        if (patients == null || patients.isEmpty()) {
            return;
        }

        Date[] calendarDayWindow = currentCalendarDayWindow();
        // 今日新收口径：北京时间今日 00:00（含）至当前时刻，未来入科不计；
        // 与卡头 24h 新收标识（昨日 08:00~今日 08:00）和大屏本班新收是三种口径，勿混用。
        Date markNow = new Date();
        for (Patient patient : patients) {
            Date admittedAt = patient.getIcuAdmissionTime();
            patient.setNewAdmission(admittedAt != null
                    && !admittedAt.before(calendarDayWindow[0])
                    && !admittedAt.after(markNow));
            patient.setNewAdmission24h(DeptOverviewService.isNewAdmission24h(admittedAt, markNow));
            String admissionType = patient.getAdmissionType() == null ? "" : patient.getAdmissionType().trim();
            patient.setHospitalAdmission(AdmissionTypeFlags.hospitalAdmission(admissionType));
            patient.setSurgeryAdmission(AdmissionTypeFlags.surgeryAdmission(admissionType));
            patient.setTransferIn(AdmissionTypeFlags.transferIn(admissionType));
        }

        Set<String> patientIds = patients.stream()
                .map(Patient::getId)
                .filter(value -> value != null && !value.trim().isEmpty())
                .collect(Collectors.toSet());
        Map<String, Date> admissionById = new HashMap<>();
        for (Patient patient : patients) {
            if (patient.getId() != null) admissionById.put(patient.getId(), patient.getIcuAdmissionTime());
        }
        Map<String, Map<String, RiskAssessment>> scoreMap =
                findLatestScores(patientIds, cardScoreTypes(), admissionById, markNow);

        Set<String> hisPids = patients.stream()
                .map(Patient::getHisPid)
                .filter(value -> value != null && !value.trim().isEmpty())
                .collect(Collectors.toSet());
        Map<String, Date> admissionByHisPid = new HashMap<>();
        for (Patient patient : patients) {
            if (patient.getHisPid() != null && !patient.getHisPid().trim().isEmpty()) {
                admissionByHisPid.put(patient.getHisPid().trim(), patient.getIcuAdmissionTime());
            }
        }
        Map<String, RiskAssessment> vteMap =
                vteAssessmentService.findLatestByPatientGuids(hisPids, admissionByHisPid, markNow);
        if (vteMap == null) {
            // 来源不可用：卡片不出 VTE 标签，不冒充“无风险”
            vteMap = Collections.emptyMap();
        }

        for (Patient patient : patients) {
            Map<String, RiskAssessment> patientScores = scoreMap.getOrDefault(patient.getId(), Collections.emptyMap());
            patient.setPipeRisk(patientScores.get(pipeScoreType == null ? "" : pipeScoreType.trim()));
            patient.setPressureDamageRisk(pickPressure(patientScores));
            patient.setNutritionRisk(patientScores.get(NUTRITION));
            if (fallScoreType != null && !fallScoreType.trim().isEmpty()) {
                patient.setFallRisk(patientScores.get(fallScoreType.trim()));
            }
            patient.setVteRisk(patient.getHisPid() == null ? null : vteMap.get(patient.getHisPid().trim()));
        }
    }

    /** 压力性损伤评分：跨类型按评估时间取最新（同时间按配置优先级），不按类型优先级压过更新的评估。 */
    public RiskAssessment pickPressure(Map<String, RiskAssessment> byType) {
        if (byType == null) {
            return null;
        }
        RiskAssessment best = null;
        for (String type : getPressureTypes()) {
            RiskAssessment risk = byType.get(type);
            if (risk == null) continue;
            if (best == null) { best = risk; continue; }
            Date t = risk.getAssessTime();
            Date bt = best.getAssessTime();
            if (t != null && (bt == null || t.after(bt))) best = risk;
        }
        return best;
    }

    public List<String> getPressureTypes() {
        List<String> types = new ArrayList<>();
        if (pressureScoreTypesRaw != null) {
            for (String s : pressureScoreTypesRaw.split(",")) {
                if (!s.trim().isEmpty()) {
                    types.add(s.trim());
                }
            }
        }
        if (types.isEmpty()) {
            types.add(PRESSURE);
        }
        return types;
    }

    /** 患者卡片/大屏统一查询的 scoreType 集合。 */
    public List<String> cardScoreTypes() {
        List<String> types = new ArrayList<>();
        if (pipeScoreType != null && !pipeScoreType.trim().isEmpty()) {
            types.add(pipeScoreType.trim());
        }
        types.addAll(getPressureTypes());
        types.add(NUTRITION);
        if (fallScoreType != null && !fallScoreType.trim().isEmpty()) {
            types.add(fallScoreType.trim());
        }
        return types;
    }

    public Map<String, Map<String, RiskAssessment>> findLatestScores(Set<String> patientIds) {
        return findLatestScores(patientIds, cardScoreTypes());
    }

    public Map<String, Map<String, RiskAssessment>> findLatestScores(Set<String> patientIds, List<String> scoreTypes) {
        return findLatestScores(patientIds, scoreTypes, Collections.emptyMap(), new Date());
    }

    /**
     * 最新有效评估：评估时间须不晚于 now，且有入科时间时不早于入科时间；
     * 分值超量程或无法解析的记录视为无效，回退上一条有效记录，不截断小数。
     */
    public Map<String, Map<String, RiskAssessment>> findLatestScores(
            Set<String> patientIds, List<String> scoreTypes,
            Map<String, Date> admissionByPatientId, Date now) {
        if (patientIds == null || patientIds.isEmpty() || scoreTypes == null || scoreTypes.isEmpty()) {
            return Collections.emptyMap();
        }
        Date asOf = now == null ? new Date() : now;
        Query query = new Query(Criteria.where("pid").in(patientIds)
                .and("scoreType").in(scoreTypes)
                .and("valid").is(true));
        query.with(Sort.by(Sort.Direction.DESC, "time"));

        List<Document> documents = mongoTemplate.find(query, Document.class, scoreCollection);
        Map<String, Map<String, RiskAssessment>> latest = new HashMap<>();
        for (Document document : documents) {
            String pid = valueAsId(document.get("pid"));
            String scoreType = document.getString("scoreType");
            if (pid == null || scoreType == null) {
                continue;
            }
            Map<String, RiskAssessment> byType = latest.computeIfAbsent(pid, ignored -> new HashMap<>());
            if (byType.containsKey(scoreType)) {
                continue;
            }
            Date time = document.getDate("time");
            if (!isAssessTimeValid(time, admissionByPatientId == null ? null : admissionByPatientId.get(pid), asOf)) {
                continue;
            }
            Object rawTotal = document.get("total");
            Double total = valueAsDouble(rawTotal);
            String conclusion = document.getString("conclusion");
            boolean hasConclusion = conclusion != null && !conclusion.trim().isEmpty();
            if (rawTotal != null && total == null) continue;
            if (total == null && !hasConclusion) continue;
            if (total != null && !inRange(scoreType, total)) continue;
            byType.put(scoreType, assessmentForValue(scoreType, total, time, conclusion));
        }
        return latest;
    }

    /** 评估时效：time 不得晚于当前时刻；有入科时间时不得早于入科。 */
    public static boolean isAssessTimeValid(Date time, Date admissionTime, Date now) {
        if (time == null || now == null || time.after(now)) return false;
        return admissionTime == null || !time.before(admissionTime);
    }

    /** 评估超过 48 小时为过期（stale）。 */
    public static boolean isStale(Date time, Date now) {
        return time != null && now != null && now.getTime() - time.getTime() > 48L * 3600_000L;
    }

    /** 已知量表量程；未知量表只拒绝负分。超量程返回 false，等级按 unknown 处理。 */
    public boolean inRange(String scoreType, double total) {
        if (Double.isNaN(total) || Double.isInfinite(total)) return false;
        if (getPressureTypes().contains(scoreType)) return total >= 6 && total <= 23; // Braden
        if (NUTRITION.equals(scoreType)) return total >= 0 && total <= 7; // NRS-2002
        if (fallScoreType != null && fallScoreType.trim().equals(scoreType)) return total >= 0 && total <= 125; // Morse
        return total >= 0;
    }

    public RiskAssessment assessmentFor(String scoreType, Integer total, Date time) {
        return assessmentForValue(scoreType, total == null ? null : total.doubleValue(), time, null);
    }

    public RiskAssessment assessmentFor(String scoreType, Integer total, Date time, String conclusion) {
        return assessmentForValue(scoreType, total == null ? null : total.doubleValue(), time, conclusion);
    }

    /**
     * @param conclusion 院内录入的结论（如跌倒评估“高风险”），优先于自算阈值；
     *                   分值保留小数参与判定，不截断（如 Braden 12.5 不按 12 判高危）。
     */
    public RiskAssessment assessmentForValue(String scoreType, Double total, Date time, String conclusion) {
        String level = "unknown";
        String result = "未分级";
        String scoreText = total == null ? null : formatScore(total);
        if (total != null && !inRange(scoreType, total)) {
            return new RiskAssessment("unknown", "未分级", scoreText, time, scoreType);
        }
        // 跌倒、压疮优先使用院内结论，保留极度风险等原始分级
        if (((fallScoreType != null && fallScoreType.trim().equals(scoreType))
                || getPressureTypes().contains(scoreType))
                && conclusion != null && !conclusion.trim().isEmpty()) {
            level = levelFromConclusion(conclusion);
            result = conclusion.trim();
            return new RiskAssessment(level, result, scoreText, time, scoreType);
        }
        if (total != null) {
            if (pipeScoreType != null && pipeScoreType.trim().equals(scoreType)) {
                if (total > 5) {
                    level = "high";
                    result = "高危";
                } else {
                    level = "low";
                    result = "低危";
                }
            } else if (getPressureTypes().contains(scoreType)) {
                if (total <= pressureExtremeMax) {
                    level = "high";
                    result = "极度危险";
                } else if (total <= pressureHighMax) {
                    level = "high";
                    result = "高危";
                } else if (total <= pressureMediumMax) {
                    level = "medium";
                    result = "中危";
                } else {
                    level = "low";
                    result = "低危";
                }
            } else if (NUTRITION.equals(scoreType)) {
                if (total >= nutritionHighMin) {
                    level = "high";
                    result = "高危";
                } else if (total >= nutritionMediumMin) {
                    level = "medium";
                    result = "中危";
                } else {
                    level = "low";
                    result = "低危";
                }
            } else if (fallScoreType != null && fallScoreType.trim().equals(scoreType)) {
                if (total >= fallHighMin) {
                    level = "high";
                    result = "高危";
                } else if (total >= fallMediumMin) {
                    level = "medium";
                    result = "中危";
                } else {
                    level = "low";
                    result = "低危";
                }
            }
        }
        return new RiskAssessment(level, result, scoreText, time, scoreType);
    }

    static String formatScore(double total) {
        if (total == Math.rint(total)) return String.valueOf((long) total);
        return String.valueOf(total);
    }

    /**
     * 结论词表（跌倒/压疮/VTE 共用）：高风险与高危都认；
     * 否定词（无/未/非/不/没有/未达/未见）修饰的高不判 high。
     */
    public static String levelFromConclusion(String conclusion) {
        if (conclusion == null || conclusion.trim().isEmpty()) return "unknown";
        String text = conclusion.trim();
        if (hasPositiveHigh(text)) return "high";
        if (text.contains("中")) return "medium";
        if (text.contains("低") || text.contains("无风险") || text.contains("无危险")) return "low";
        // 仅有被否定的高（如“非高风险”“未达高危”）：不能反推低危
        return "unknown";
    }

    private static boolean hasPositiveHigh(String text) {
        for (int i = 0; i < text.length(); i++) {
            boolean extreme = text.startsWith("极度风险", i) || text.startsWith("极度危险", i);
            boolean high = text.charAt(i) == '高';
            if (!extreme && !high) continue;
            String before = text.substring(Math.max(0, i - 3), i);
            if (before.endsWith("无") || before.endsWith("未") || before.endsWith("非")
                    || before.endsWith("不") || before.endsWith("没有")
                    || before.endsWith("未达") || before.endsWith("未见") || before.endsWith("未到")) {
                continue;
            }
            return true;
        }
        return false;
    }

    public String getFallScoreType() {
        return fallScoreType;
    }

    public String getPipeScoreType() {
        return pipeScoreType;
    }

    private Date[] currentCalendarDayWindow() {
        ZonedDateTime now = ZonedDateTime.now(HOSPITAL_ZONE);
        ZonedDateTime start = now.toLocalDate().atStartOfDay(HOSPITAL_ZONE);
        return new Date[]{Date.from(start.toInstant()), Date.from(start.plusDays(1).toInstant())};
    }

    private String valueAsId(Object value) {
        if (value instanceof ObjectId) {
            return ((ObjectId) value).toHexString();
        }
        return value == null ? null : String.valueOf(value);
    }

    private Double valueAsDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value != null) {
            try {
                return Double.parseDouble(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
