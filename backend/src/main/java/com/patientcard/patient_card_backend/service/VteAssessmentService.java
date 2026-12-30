package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.patient.RiskAssessment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class VteAssessmentService {
    private static final Logger log = LoggerFactory.getLogger(VteAssessmentService.class);

    private final JdbcTemplate jdbcTemplate;

    @Value("${vte.enabled:true}")
    private boolean enabled;

    public VteAssessmentService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * @return pid(hisPid) → 最新 VTE 评估；查询失败或功能未启用返回 null（表示“来源不可用”，不得当作 0）
     */
    public Map<String, RiskAssessment> findLatestByPatientGuids(Set<String> patientGuids) {
        return findLatestByPatientGuids(patientGuids, Collections.emptyMap(), new Date());
    }

    /**
     * 最新有效 VTE 评估：评估时间不得晚于 now，有入科时间时不得早于入科；
     * 无效的最新记录跳过，回退上一条有效记录。
     */
    public Map<String, RiskAssessment> findLatestByPatientGuids(
            Set<String> patientGuids, Map<String, Date> admissionByGuid, Date now) {
        if (!enabled) {
            return null;
        }
        if (patientGuids == null || patientGuids.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> ids = patientGuids.stream()
                .filter(value -> value != null && !value.trim().isEmpty())
                .map(String::trim)
                .collect(Collectors.toList());
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }

        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT patient_guid, assess_name, assess_value, assess_result, assess_date "
                + "FROM view_his_vte WHERE patient_guid IN (" + placeholders + ") "
                + "AND assess_date IS NOT NULL ORDER BY assess_date DESC";
        Map<String, RiskAssessment> latest = new LinkedHashMap<>();
        Date asOf = now == null ? new Date() : now;
        try {
            jdbcTemplate.query(sql, ids.toArray(), rs -> {
                String patientGuid = rs.getString("patient_guid");
                if (patientGuid == null || latest.containsKey(patientGuid)) return;
                Timestamp timestamp = rs.getTimestamp("assess_date");
                Date assessDate = timestamp == null ? null : new Date(timestamp.getTime());
                Date admission = admissionByGuid == null ? null : admissionByGuid.get(patientGuid);
                if (!PatientRiskService.isAssessTimeValid(assessDate, admission, asOf)) return;
                String result = rs.getString("assess_result");
                latest.put(patientGuid, new RiskAssessment(
                        normalizeVteLevel(result),
                        result,
                        rs.getString("assess_value"),
                        assessDate,
                        rs.getString("assess_name")
                ));
            });
        } catch (Exception ex) {
            // VTE 数据源异常：返回 null 让调用方把指标降级为“不可用”，而不是伪装成 0
            log.warn("VTE assessment query failed: {}", ex.getMessage());
            return null;
        }
        return latest;
    }

    /** 与跌倒/压疮同一词表：高风险与高危都认，否定词修饰的高不判 high。 */
    static String normalizeVteLevel(String result) {
        return PatientRiskService.levelFromConclusion(result);
    }
}
