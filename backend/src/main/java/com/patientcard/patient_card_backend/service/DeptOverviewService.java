package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.ConfigBed;
import com.patientcard.patient_card_backend.model.Department;
import com.patientcard.patient_card_backend.model.overview.DepartureEvent;
import com.patientcard.patient_card_backend.model.overview.ChangeItem;
import com.patientcard.patient_card_backend.model.overview.GroupSummary;
import com.patientcard.patient_card_backend.model.overview.MetricValue;
import com.patientcard.patient_card_backend.model.overview.OverviewPatient;
import com.patientcard.patient_card_backend.model.overview.OverviewScope;
import com.patientcard.patient_card_backend.model.overview.OverviewSnapshot;
import com.patientcard.patient_card_backend.model.patient.RiskAssessment;
import com.patientcard.patient_card_backend.repository.ConfigBedRepository;
import com.patientcard.patient_card_backend.repository.DepartmentRepository;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 科室概览/大交班大屏快照服务。
 * 口径遵循《重症医学科科室概览与大交班大屏需求文档 V1.0》：来源缺失显示不可用，不用 0 掩盖；
 * 当前状态与事件窗两种时间口径分开；同一快照内指标/分组/下钻同源一致。
 */
@Service
public class DeptOverviewService {

    private static final ZoneId HOSPITAL_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String UNGROUPED = "未分组";
    /** 本班变化清单单次返回上限，超出记入质量说明而不是静默丢弃 */
    private static final int MAX_CHANGES = 300;

    private final MongoTemplate mongoTemplate;
    private final PatientRiskService riskService;
    private final VteAssessmentService vteService;
    private final DepartmentRepository departmentRepository;
    private final ConfigBedRepository configBedRepository;
    private final CardDetailService cardDetailService;
    private final DepartmentGroupMappingService groupMappingService;
    private final OpoMarkService opoMarkService;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection;
    @Value("${mongo.collections.deviceBind:deviceBind}")
    private String deviceBindCollection;
    /** 床旁采集集合（code=param_HuXiMoShi，strVal=呼吸模式，按 pid 关联患者；固定呼吸机不在 deviceBind 中，靠采集识别） */
    @Value("${mongo.collections.bedside:bedside}")
    private String bedsideCollection;
    /** 解绑时间字段：为空/缺失=未解绑；晚于 asOf=查询时刻仍绑定 */
    @Value("${overview.ventilator.unbind-field:unBindTime}")
    private String ventilatorUnbindField;
    /** 呼吸机模式参数码（按顺序作为优先级，取最新非空 strVal） */
    @Value("${overview.ventilator.mode-codes:param_HuXiMoShi,param_vent_mode}")
    private String ventilatorModeCodesRaw;
    /** 床旁采集视为“呼吸机在用”的时间窗（小时）：固定呼吸机无绑定记录，按最近采集时间判定 */
    @Value("${overview.ventilator.capture-window-hours:24}")
    private int ventilatorCaptureWindowHours;
    /** 可选：设备类型字段与取值（留空=表内记录全部计为呼吸机） */
    @Value("${overview.ventilator.type-field:type}")
    private String ventilatorTypeField;
    @Value("${overview.ventilator.type-values:vent}")
    private String ventilatorTypeValues;
    /** 离科事件时间字段（按优先级取第一个非空值） */
    private String[] departureTimeFields;
    @Value("${overview.departure.time-fields:icuDischargeTime,dischargeTime}")
    private String departureTimeFieldsRaw;
    @Value("${overview.refresh-seconds:60}")
    private int refreshSeconds;
    @Value("${overview.snapshot-ttl-seconds:600}")
    private long snapshotTtlSeconds;

    private final Map<String, CacheEntry> snapshotCache = new ConcurrentHashMap<>();

    public DeptOverviewService(MongoTemplate mongoTemplate,
                               PatientRiskService riskService,
                               VteAssessmentService vteService,
                               DepartmentRepository departmentRepository,
                               ConfigBedRepository configBedRepository,
                               CardDetailService cardDetailService,
                               DepartmentGroupMappingService groupMappingService,
                               OpoMarkService opoMarkService) {
        this.mongoTemplate = mongoTemplate;
        this.riskService = riskService;
        this.vteService = vteService;
        this.departmentRepository = departmentRepository;
        this.configBedRepository = configBedRepository;
        this.cardDetailService = cardDetailService;
        this.groupMappingService = groupMappingService;
        this.opoMarkService = opoMarkService;
    }

    public OverviewScope resolveScope(String deptCode) {
        String normalized = normalize(deptCode);
        String deptName = null;
        try {
            deptName = departmentRepository.findAll().stream()
                    .filter(d -> normalized.equals(normalize(d.getCode())))
                    .map(Department::getName)
                    .findFirst().orElse(null);
        } catch (Exception ignored) {
            // 科室名称不可得时降级为编码展示
        }
        if (deptName == null) {
            deptName = normalized;
        }
        return new OverviewScope("icu-" + normalized, null, normalized, deptName,
                List.of(normalized), List.of("read"));
    }

    /**
     * @param windowPreset prevShift=上一已完成班次；last24h=最近 24 小时；
     *                     缺省时若显式给了 eventFrom/eventTo 则按自定义区间，否则回退上一班。
     *                     窗口由后端计算，客户端只选择口径，避免前端时钟偏差进入统计。
     */
    public OverviewSnapshot buildSnapshot(String deptCode, Date eventFrom, Date eventTo, String windowPreset) {
        String normalized = normalize(deptCode);
        Date asOf = new Date();

        String preset = normalizePreset(windowPreset);
        Date[] window;
        String windowLabel;
        if ("last24h".equals(preset)) {
            window = new Date[]{new Date(asOf.getTime() - 24L * 3600_000L), asOf};
            windowLabel = "最近 24 小时";
        } else if ("prevShift".equals(preset)) {
            window = cardDetailService.resolvePrevShiftWindow(normalized, asOf);
            windowLabel = "上一班";
        } else if (eventFrom != null && eventTo != null && eventTo.after(eventFrom)) {
            window = new Date[]{eventFrom, eventTo};
            windowLabel = "自定义区间";
            preset = "custom";
        } else {
            // 默认事件窗 = 上一已完成班次（读 banCiInfoList；无配置回退业务日 8~8）
            window = cardDetailService.resolvePrevShiftWindow(normalized, asOf);
            windowLabel = "上一班";
            preset = "prevShift";
        }
        eventFrom = window[0];
        eventTo = window[1];
        // 新收标识固定口径：昨日 08:00 ~ 今日 08:00，不随事件窗切换
        Date[] newAdmitWindow = newAdmissionWindow(asOf);

        List<String> qualityNotes = new ArrayList<>();

        // 1. 当前在科患者（先定授权范围集合，再做聚合，符合文档 5.2）
        List<Document> docs = mongoTemplate.find(
                new Query(Criteria.where("deptCode").is(normalized).and("status").is("admitted")),
                Document.class, patientCollection);
        docs = dedupeAdmitted(docs, qualityNotes);

        // 其他手动标记（绑患者+住院段）：仅对当前在科且同一住院段生效。
        // 读取失败不拖垮快照，但指标标 partial 并明示，不能按无标记冒充准确计数。
        Map<String, Document> opoMarks;
        boolean opoAvailable;
        try {
            opoMarks = opoMarkService.marksByPatientId(normalized);
            opoAvailable = true;
        } catch (Exception ex) {
            opoMarks = Collections.emptyMap();
            opoAvailable = false;
            qualityNotes.add("其他标记读取失败，在科与临床指标可能包含其他占床患者");
        }

        List<ConfigBed> rawBeds = safeBeds(normalized);
        boolean bedsAvailable = rawBeds != null;
        if (!bedsAvailable) {
            qualityNotes.add("床位配置读取失败，床位总数与空床暂不可用");
            rawBeds = Collections.emptyList();
        }
        List<ConfigBed> beds = dedupeBeds(rawBeds, qualityNotes);
        Map<String, String> bedDisplay = new HashMap<>();
        for (ConfigBed bed : beds) {
            if (bed.getHisName() != null && bed.getShowName() != null) {
                bedDisplay.put(bed.getHisName(), bed.getShowName());
            }
        }

        Set<String> ids = new HashSet<>();
        Set<String> hisPids = new HashSet<>();
        Map<String, Document> docById = new LinkedHashMap<>();
        Map<String, String> groupAliases = groupMappingService.mapping(normalized);
        for (Document doc : docs) {
            String id = valueAsId(doc.get("_id"));
            if (id == null) {
                continue;
            }
            ids.add(id);
            docById.put(id, doc);
            String hisPid = doc.getString("hisPid");
            if (hisPid != null && !hisPid.trim().isEmpty()) {
                hisPids.add(hisPid.trim());
            }
        }

        // 2. 风险评估（score 集合，valid=true 按 time 最新；类型集合由 PatientRiskService 统一给出）
        String fallType = riskService.getFallScoreType();
        Map<String, Date> admissionById = new HashMap<>();
        Map<String, Date> admissionByHisPid = new HashMap<>();
        for (Document doc : docs) {
            String id = valueAsId(doc.get("_id"));
            if (id != null) admissionById.put(id, doc.getDate("icuAdmissionTime"));
            String hisPid = doc.getString("hisPid");
            if (hisPid != null && !hisPid.trim().isEmpty()) {
                admissionByHisPid.put(hisPid.trim(), doc.getDate("icuAdmissionTime"));
            }
        }
        Map<String, Map<String, RiskAssessment>> scoreMap = riskService.findLatestScores(
                ids, riskService.cardScoreTypes(), admissionById, asOf);

        // 3. VTE（MySQL 视图）：null=未启用或查询失败 → 指标按不可用展示，不冒充 0
        Map<String, RiskAssessment> vteMap = vteService.findLatestByPatientGuids(hisPids, admissionByHisPid, asOf);
        boolean vteAvailable = vteMap != null;
        if (vteMap == null) {
            vteMap = Collections.emptyMap();
        }

        // 4. 呼吸机：deviceBind 未解绑 / 解绑时间晚于 asOf；null=查询失败 → 指标不可用。
        //    固定呼吸机不进 deviceBind，另按 bedside 近窗 param_HuXiMoShi 采集判定“在用”；
        //    模式只取采集时效窗内最新非空值并标采集时间；采集查询失败只记质量说明，退回仅绑定口径。
        Map<String, String> boundDevices = findActiveVentBinds(ids, hisPids, asOf, qualityNotes);
        boolean ventilatorAvailable = boundDevices != null;
        Set<String> boundPids = boundDevices == null ? Collections.emptySet() : boundDevices.keySet();
        Set<String> ventCandidates = new HashSet<>(ids);
        ventCandidates.addAll(hisPids);
        boolean capturesAvailable;
        VentCaptureInfo ventCaptures = findVentCaptures(ventCandidates, asOf, qualityNotes);
        capturesAvailable = ventCaptures != null;
        if (ventCaptures == null) {
            ventCaptures = new VentCaptureInfo();
        }
        final VentCaptureInfo captures = ventCaptures;

        // 5. 组装患者卡
        List<OverviewPatient> patients = new ArrayList<>();
        // 临床 KPI 口径定版：除危急值/交班清单/床位占用外，均排除「其他」标记患者
        int fallUnassessed = 0, pressureUnassessed = 0, pipeUnassessed = 0;
        int nutritionUnassessed = 0, vteUnassessed = 0;
        int fallAssessed = 0, pressureAssessed = 0, pipeAssessed = 0;
        int nutritionAssessed = 0, vteAssessed = 0;
        int fallStale = 0, pressureStale = 0, pipeStale = 0, nutritionStale = 0, vteStale = 0;
        int fallHigh = 0;
        int pressureHigh = 0;
        int pipeHigh = 0;
        int nutritionHigh = 0;
        int vteHigh = 0;
        int ventilatorCount = 0;
        int newInDept = 0;
        int surgeryCount = 0;
        int transferInCount = 0;
        int missingAdmissionTime = 0, missingAdmissionType = 0, missingHisPid = 0;

        List<String> fallHighIds = new ArrayList<>();
        List<String> pressureHighIds = new ArrayList<>();
        List<String> ventilatorIds = new ArrayList<>();
        List<String> newInDeptIds = new ArrayList<>();
        List<String> attentionIds = new ArrayList<>();

        for (Document doc : docs) {
            String id = valueAsId(doc.get("_id"));
            if (id == null) {
                continue;
            }
            OverviewPatient p = new OverviewPatient();
            p.setId(id);
            p.setHisPid(blankToNull(doc.getString("hisPid")));
            p.setBed(bedDisplay.getOrDefault(doc.getString("hisBed"),
                    doc.getString("hisBed")));
            p.setName(doc.getString("name"));
            p.setMrn(doc.getString("mrn"));
            p.setAllergy(blankToNull(doc.getString("allergic")));
            p.setDiagnosis(blankToNull(doc.getString("clinicalDiagnosis")));
            p.setMedicalGroup(blankToNull(DepartmentGroupMappingService.displayName(doc.getString("medicalGroup"), groupAliases)));
            p.setOpo(OpoMarkService.markAppliesTo(opoMarks.get(id), doc.getString("hisPid"), doc.getDate("icuAdmissionTime")));
            p.setBedDoctor(blankToNull(doc.getString("bedDoctor")));
            p.setResponsibleNurse(blankToNull(doc.getString("responsibleNurse")));
            p.setAge(calcAge(doc.getDate("birthday"), asOf));
            p.setGender(normalizeGender(doc.get("gender")));
            p.setAdmissionTime(doc.getDate("icuAdmissionTime"));
            if (p.getAdmissionTime() != null) {
                p.setIcuDays(calendarDaysInclusive(asOf, p.getAdmissionTime()));
            }
            String admissionType = doc.getString("admissionType");
            if (admissionType == null) {
                admissionType = "";
            }
            admissionType = admissionType.trim();
            // 本班新收：事件窗内入科且入科时间不晚于当前时刻（未来入科不计）
            boolean isNew = p.getAdmissionTime() != null
                    && !p.getAdmissionTime().before(eventFrom) && p.getAdmissionTime().before(eventTo)
                    && !p.getAdmissionTime().after(asOf);
            p.setNewAdmission(isNew);
            p.setNewAdmission24h(isNewAdmission24h(p.getAdmissionTime(), asOf));
            p.setHospitalAdmission(AdmissionTypeFlags.hospitalAdmission(admissionType));
            p.setSurgeryAdmission(AdmissionTypeFlags.surgeryAdmission(admissionType));
            p.setTransferIn(AdmissionTypeFlags.transferIn(admissionType));

            String hisPid = p.getHisPid();
            boolean bound = boundPids.contains(id) || (hisPid != null && boundPids.contains(hisPid));
            // 固定呼吸机无 deviceBind 记录：采集窗内有呼吸模式采集同样计为在用
            boolean captured = captures.recentPids.contains(id)
                    || (hisPid != null && captures.recentPids.contains(hisPid));
            boolean ventilator = bound || captured;
            p.setVentilator(ventilator);
            String ventMode = captures.modes.get(id);
            if (ventMode == null && hisPid != null) {
                ventMode = captures.modes.get(hisPid);
            }
            p.setVentMode(ventMode);
            Date ventModeTime = captures.modeTimes.get(id);
            if (ventModeTime == null && hisPid != null) ventModeTime = captures.modeTimes.get(hisPid);
            p.setVentModeTime(ventMode == null ? null : ventModeTime);

            Map<String, RiskAssessment> scores = scoreMap.getOrDefault(id, Collections.emptyMap());
            RiskAssessment fall = scores.get(fallType);
            RiskAssessment pressure = riskService.pickPressure(scores);
            RiskAssessment pipe = scores.get(riskService.getPipeScoreType());
            RiskAssessment nutrition = scores.get(PatientRiskService.NUTRITION);
            RiskAssessment vte = hisPid == null ? null : vteMap.get(hisPid);

            applyLevel(p, "fall", fall, asOf);
            applyLevel(p, "pressure", pressure, asOf);
            applyLevel(p, "pipe", pipe, asOf);
            applyLevel(p, "nutrition", nutrition, asOf);
            if (vte != null) {
                p.setVteLevel(vte.getLevel() == null ? "unknown" : vte.getLevel());
                p.setVteResult(vte.getResult());
                p.setVteAssessTime(vte.getAssessTime());
                p.setVteStale(PatientRiskService.isStale(vte.getAssessTime(), asOf));
            } else {
                p.setVteLevel("none");
            }

            if (!Boolean.TRUE.equals(p.getOpo())) {
                if (p.getAdmissionTime() == null) missingAdmissionTime++;
                if (admissionType.isEmpty()) missingAdmissionType++;
                if (hisPid == null || hisPid.trim().isEmpty()) missingHisPid++;
                if (isAssessed(p.getFallLevel())) fallAssessed++; else fallUnassessed++;
                if (isAssessed(p.getPressureLevel())) pressureAssessed++; else pressureUnassessed++;
                if (isAssessed(p.getPipeLevel())) pipeAssessed++; else pipeUnassessed++;
                if (isAssessed(p.getNutritionLevel())) nutritionAssessed++; else nutritionUnassessed++;
                if (isAssessed(p.getVteLevel())) vteAssessed++; else vteUnassessed++;
                if (Boolean.TRUE.equals(p.getFallStale())) fallStale++;
                if (Boolean.TRUE.equals(p.getPressureStale())) pressureStale++;
                if (Boolean.TRUE.equals(p.getPipeStale())) pipeStale++;
                if (Boolean.TRUE.equals(p.getNutritionStale())) nutritionStale++;
                if (Boolean.TRUE.equals(p.getVteStale())) vteStale++;
                if ("high".equals(p.getFallLevel())) { fallHigh++; fallHighIds.add(id); }
                if ("high".equals(p.getPressureLevel())) { pressureHigh++; pressureHighIds.add(id); }
                if ("high".equals(p.getPipeLevel())) pipeHigh++;
                if ("high".equals(p.getNutritionLevel())) nutritionHigh++;
                if ("high".equals(p.getVteLevel())) vteHigh++;
                if (ventilator) { ventilatorCount++; ventilatorIds.add(id); }
                if (isNew) { newInDept++; newInDeptIds.add(id); }
                if (p.getSurgeryAdmission()) surgeryCount++;
                if (p.getTransferIn()) transferInCount++;
                if (ventilator || isNew || "high".equals(p.getFallLevel())
                        || "high".equals(p.getPressureLevel())) {
                    attentionIds.add(id);
                }
            }
            patients.add(p);
        }
        patients.sort(Comparator.comparing(p -> bedSortValue(p.getBed())));

        // 5.1 高频重症指标（三管/CRRT/ECMO/微泵/出入量/评分/隔离/危急值/抢救/UEX）+ 本班变化清单
        Date[] ioWindow = cardDetailService.resolveBalanceWindow(normalized, asOf);
        Date[] nightWindow = cardDetailService.resolveNightWindow(normalized, asOf);
        List<ChangeItem> changes = new ArrayList<>();
        cardDetailService.enrich(patients, normalized, asOf, ioWindow, nightWindow,
                new Date[]{eventFrom, eventTo}, changes, qualityNotes);

        // 6. 离科事件（事件窗内，按现有字段最佳努力分类）
        List<DepartureEvent> departures = findDepartures(normalized, eventFrom, eventTo, opoMarks, qualityNotes);
        int diedCount = 0, transferredCount = 0, dischargedCount = 0, departedUnknownCount = 0, newDeparted = 0;
        List<String> diedIds = new ArrayList<>();
        List<String> transferredIds = new ArrayList<>();
        List<String> dischargedIds = new ArrayList<>();
        List<String> departedUnknownIds = new ArrayList<>();
        List<String> newDepartedIds = new ArrayList<>();
        for (DepartureEvent e : departures) {
            switch (e.getType()) {
                case "died":
                    diedCount++;
                    diedIds.add(e.getId());
                    break;
                case "transferred":
                    transferredCount++;
                    transferredIds.add(e.getId());
                    break;
                case "discharged":
                    dischargedCount++;
                    dischargedIds.add(e.getId());
                    break;
                default:
                    departedUnknownCount++;
                    departedUnknownIds.add(e.getId());
            }
            if (!Boolean.TRUE.equals(e.getOpo()) && e.getAdmissionTime() != null
                    && !e.getAdmissionTime().before(eventFrom) && e.getAdmissionTime().before(eventTo)
                    && !e.getAdmissionTime().after(asOf)) {
                newDeparted++;
                newDepartedIds.add(e.getId());
            }
        }

        // 7. 分组（medicalGroup；未分组独立成组，合计=在科数）
        List<GroupSummary> groups = buildGroups(patients);

        // 7.1 本班变化清单：入科 + 离科（危急值/评分/管路/设备/微泵已在 enrich 中采集）
        for (OverviewPatient p : patients) {
            if (Boolean.TRUE.equals(p.getNewAdmission())) {
                String detail = (p.getSurgeryAdmission() ? "手术入科" : "")
                        + (p.getTransferIn() ? "转入入科" : "");
                if (detail.isEmpty()) detail = "常规入科";
                ChangeItem admission = new ChangeItem(p.getId(), p.getBed(), p.getName(),
                        "admission", "本班新收", detail, p.getAdmissionTime(), "患者记录", "both");
                admission.setOpo(Boolean.TRUE.equals(p.getOpo()));
                changes.add(admission);
            }
        }
        for (DepartureEvent e : departures) {
            ChangeItem departure = new ChangeItem(e.getId(), e.getBed(), e.getName(),
                    "departure", e.getTypeLabel(),
                    e.getSourceType() == null ? e.getTypeLabel() : e.getSourceType(),
                    e.getTime(), "患者记录", "both");
            departure.setOpo(Boolean.TRUE.equals(e.getOpo()));
            changes.add(departure);
        }
        changes.sort(Comparator.comparing(ChangeItem::getTime,
                Comparator.nullsLast(Comparator.reverseOrder())));
        int changesTotal = changes.size();
        if (changes.size() > MAX_CHANGES) {
            qualityNotes.add("本班变化共 " + changesTotal + " 条，仅显示最近 " + MAX_CHANGES
                    + " 条，另有 " + (changesTotal - MAX_CHANGES) + " 项未显示");
            changes = new ArrayList<>(changes.subList(0, MAX_CHANGES));
        }

        // 8. 指标（来源缺失 value=null + unavailable，禁止置 0）
        String asOfText = formatTime(asOf);
        String excludeOpoNote = "不含「其他」标记患者";
        String opoPartial = opoAvailable ? null : "partial";

        boolean criticalAvailable = qualityNotes.stream()
                .noneMatch(n -> n.startsWith(CardDetailService.NOTE_CRITICAL_FAILED));
        int criticalPendingTotal = sumInt(patients, OverviewPatient::getCriticalPending);
        int criticalHandledTotal = sumInt(patients, OverviewPatient::getCriticalHandled);
        int criticalCarriedTotal = sumInt(patients, OverviewPatient::getCriticalCarried);
        int criticalUnknownTotal = sumInt(patients, OverviewPatient::getCriticalUnknown);
        int criticalUnknownPatients = (int) patients.stream()
                .filter(p -> p.getHisPid() == null || p.getHisPid().trim().isEmpty()).count();
        List<String> criticalPendingIds = patients.stream()
                .filter(p -> p.getCriticalPending() != null && p.getCriticalPending() > 0)
                .map(OverviewPatient::getId).collect(Collectors.toList());
        List<String> criticalCarriedIds = patients.stream()
                .filter(p -> p.getCriticalCarried() != null && p.getCriticalCarried() > 0)
                .map(OverviewPatient::getId).collect(Collectors.toList());
        List<String> criticalHandledIds = patients.stream()
                .filter(p -> p.getCriticalHandled() != null && p.getCriticalHandled() > 0)
                .map(OverviewPatient::getId).collect(Collectors.toList());

        // 在科人数不含其他，其他单独计数；床位占用与空床口径含其他（床确实占着）
        int[] split = splitInDeptAndOpo(patients);
        int inDeptCount = split[0];
        int opoCount = split[1];
        // 床位：配置床去重后计数；占用含非配置床或占用率超 100% 标 partial
        Set<String> configBedKeys = new HashSet<>();
        for (ConfigBed bed : beds) {
            configBedKeys.add(bedKey(bed.getHisName()));
            configBedKeys.add(bedKey(bed.getShowName()));
        }
        configBedKeys.remove("");
        int nonConfigOccupied = (int) patients.stream()
                .filter(p -> p.getBed() != null && !configBedKeys.contains(bedKey(p.getBed()))).count();
        boolean bedsEmpty = !bedsAvailable || beds.isEmpty();
        Integer occupancy = bedsEmpty ? null
                : (int) Math.round(patients.size() * 100.0 / beds.size());
        boolean occupancyPartial = !bedsEmpty && (occupancy > 100 || nonConfigOccupied > 0);
        if (occupancyPartial) {
            qualityNotes.add("床位占用含非配置床 " + nonConfigOccupied + " 张，占用比例仅供参考");
        }

        List<MetricValue> metrics = new ArrayList<>();
        metrics.add(metric("inDept", "当前在科人数", inDeptCount, "人", "current",
                opoAvailable ? "ok" : "partial", true, asOfText, inDeptCount, 0,
                "不含「其他」占床（单独计数）" + (opoAvailable ? "" : "；其他标记读取失败，本数可能偏高")));
        metrics.add(metric("opoOccupied", "其他占床", opoAvailable ? opoCount : null, "人", "current",
                opoAvailable ? "ok" : "unavailable", opoAvailable, asOfText,
                opoAvailable ? opoCount : null, opoAvailable ? 0 : null,
                opoAvailable ? "医护在病人卡片页手动标记，绑患者与本次住院，离科或再入科需重新确认"
                        : "其他标记读取失败，暂不可用"));
        metrics.add(metric("openBeds", "床位总数", bedsEmpty ? null : beds.size(), "张", "current",
                bedsEmpty ? "unavailable" : "partial", false, asOfText,
                bedsEmpty ? null : beds.size(), bedsEmpty ? null : 0,
                bedsEmpty ? "床位配置为空或读取失败，暂不可用，不按 0 张显示"
                        : "科室配置床位（已去重），无开放/停用状态"));
        metrics.add(metric("occupancyPercent", "当前占用比例", occupancy, "%", "current",
                bedsEmpty ? "unavailable" : "partial", false, asOfText,
                bedsEmpty ? null : patients.size(), bedsEmpty ? null : nonConfigOccupied,
                bedsEmpty ? "床位数据不可用，占用比例暂不可用"
                        : "瞬时占用比例，分子含「其他」占床" + (nonConfigOccupied > 0
                        ? "；含非配置床 " + nonConfigOccupied + " 张" : "")));
        metrics.add(ventilatorAvailable
                ? metric("ventilator", "呼吸机在用", ventilatorCount, "人", "current",
                (capturesAvailable && opoAvailable) ? "ok" : "partial", true, asOfText,
                inDeptCount, 0, excludeOpoNote + "；设备绑定在用或近 " + ventilatorCaptureWindowHours
                + " 小时有呼吸模式采集计入" + (capturesAvailable ? "" : "；呼吸模式采集查询失败，本次仅按设备绑定统计"))
                : metric("ventilator", "呼吸机在用", null, "人", "current", "unavailable", false, asOfText,
                null, null, "呼吸机设备记录查询失败，指标不可用"));
        metrics.add(riskMetric("fallHigh", "跌倒高风险", fallHigh, fallAssessed, fallUnassessed, fallStale,
                opoAvailable, asOfText, excludeOpoNote));
        metrics.add(riskMetric("pressureHigh", "压力性损伤高风险（压疮）", pressureHigh,
                pressureAssessed, pressureUnassessed, pressureStale, opoAvailable, asOfText,
                excludeOpoNote + "；为高风险人数，非已有损伤人数"));
        int newAdmissionTotal = newInDept + newDeparted;
        String newLabel = "prevShift".equals(preset) ? "本班新收（含已离科）"
                : "last24h".equals(preset) ? "最近24小时新收（含已离科）" : "事件窗新收（含已离科）";
        metrics.add(metric("newAdmissions", newLabel, newAdmissionTotal, "人", "event-window",
                (missingAdmissionTime > 0 || !opoAvailable) ? "partial" : "ok", true, asOfText,
                inDeptCount - missingAdmissionTime, missingAdmissionTime,
                excludeOpoNote + "；事件窗内入科，在科 " + newInDept + " 人 + 窗内已离科 " + newDeparted + " 人"
                        + (missingAdmissionTime > 0 ? "；入科时间缺失 " + missingAdmissionTime + " 人未计" : "")));
        metrics.add(riskMetric("pipeHigh", "管道高风险", pipeHigh, pipeAssessed, pipeUnassessed,
                pipeStale, opoAvailable, asOfText, excludeOpoNote));
        metrics.add(riskMetric("nutritionHigh", "营养高风险", nutritionHigh, nutritionAssessed,
                nutritionUnassessed, nutritionStale, opoAvailable, asOfText, excludeOpoNote));
        if (vteAvailable) {
            metrics.add(riskMetric("vteHigh", "VTE高风险", vteHigh, vteAssessed, vteUnassessed,
                    vteStale, opoAvailable, asOfText,
                    excludeOpoNote + (missingHisPid > 0
                            ? "；无住院标识 " + missingHisPid + " 人 VTE 无法核对" : "")));
        } else {
            metrics.add(metric("vteHigh", "VTE高风险", null, "人", "current", "unavailable", false, asOfText,
                    null, null, "VTE 数据源未启用或查询失败，指标不可用"));
        }
        metrics.add(metric("attention", "重点关注（规则生成）", attentionIds.size(), "人", "current",
                "partial", true, asOfText, inDeptCount, 0,
                excludeOpoNote + "；规则=本班新收/呼吸机/跌倒高/压疮高 并集，非人工重点标记"));
        metrics.add(metric("transferred", "转出", transferredCount, "人", "event-window", "partial", true,
                asOfText, transferredCount, departedUnknownCount, "含「其他」标记患者（带标识）；离科方式待院内核实"));
        metrics.add(metric("discharged", "出院", dischargedCount, "人", "event-window", "partial", true,
                asOfText, dischargedCount, departedUnknownCount, "含「其他」标记患者（带标识）；离科方式待院内核实"));
        metrics.add(metric("died", "死亡", diedCount, "人", "event-window", "partial", true, asOfText,
                diedCount, departedUnknownCount, "死亡时间在事件窗内；含「其他」标记患者（带标识）"));
        metrics.add(metric("departedUnknown", "离科（方式未明）", departedUnknownCount, "人", "event-window",
                "partial", true, asOfText, departedUnknownCount, 0, "离院方式缺失或无法识别，未计入转出/出院"));
        metrics.add(metric("surgery", "手术入科", surgeryCount, "人", "current",
                (missingAdmissionType > 0 || !opoAvailable) ? "partial" : "ok", true, asOfText,
                inDeptCount - missingAdmissionType, missingAdmissionType,
                excludeOpoNote + "；入科类型含手术"));
        metrics.add(metric("transferIn", "转入入科", transferInCount, "人", "current",
                (missingAdmissionType > 0 || !opoAvailable) ? "partial" : "ok", true, asOfText,
                inDeptCount - missingAdmissionType, missingAdmissionType,
                excludeOpoNote + "；入科类型含转入"));
        metrics.add(unassessedMetric("fallUnassessed", "跌倒未评估", fallAssessed, fallUnassessed, opoAvailable, asOfText));
        metrics.add(unassessedMetric("pressureUnassessed", "压疮未评估", pressureAssessed, pressureUnassessed, opoAvailable, asOfText));
        metrics.add(unassessedMetric("pipeUnassessed", "管道未评估", pipeAssessed, pipeUnassessed, opoAvailable, asOfText));
        metrics.add(unassessedMetric("nutritionUnassessed", "营养未评估", nutritionAssessed, nutritionUnassessed, opoAvailable, asOfText));
        metrics.add(vteAvailable
                ? unassessedMetric("vteUnassessed", "VTE未评估", vteAssessed, vteUnassessed, opoAvailable, asOfText)
                : metric("vteUnassessed", "VTE未评估", null, "人", "current", "unavailable", false, asOfText,
                null, null, "VTE 数据源未启用或查询失败，指标不可用"));
        if (criticalAvailable) {
            String criticalQuality = (criticalUnknownPatients > 0 || criticalUnknownTotal > 0)
                    ? "partial" : "ok";
            String criticalNote = "含「其他」标记患者"
                    + (criticalUnknownPatients > 0
                    ? "；无住院标识 " + criticalUnknownPatients + " 人无法核对" : "")
                    + (criticalUnknownTotal > 0
                    ? "；状态无法识别 " + criticalUnknownTotal + " 项未计入未闭环" : "");
            int criticalKnown = patients.size() - criticalUnknownPatients;
            metrics.add(withAffected(metric("criticalPending", "未闭环危急值", criticalPendingTotal, "项", "current",
                    criticalQuality, true, asOfText, criticalKnown, criticalUnknownPatients,
                    "未闭环不受事件窗限制，其中跨班承接 " + criticalCarriedTotal + " 项；" + criticalNote),
                    criticalPendingIds.size()));
            metrics.add(withAffected(metric("criticalCarried", "跨班承接未闭环", criticalCarriedTotal, "项", "current",
                    criticalQuality, true, asOfText, criticalKnown, criticalUnknownPatients,
                    "发布于事件窗之前且仍未闭环，由上一班承接至本班；" + criticalNote),
                    criticalCarriedIds.size()));
            metrics.add(withAffected(metric("criticalHandled", "本窗已处置危急值", criticalHandledTotal, "项", "event-window",
                    criticalQuality, true, asOfText, criticalKnown, criticalUnknownPatients,
                    "处置时间在事件窗内且已闭环；" + criticalNote), criticalHandledIds.size()));
        } else {
            metrics.add(metric("criticalPending", "未闭环危急值", null, "项", "current", "unavailable",
                    false, asOfText, null, null, "危急值查询失败，指标不可用"));
            metrics.add(metric("criticalCarried", "跨班承接未闭环", null, "项", "current", "unavailable",
                    false, asOfText, null, null, "危急值查询失败，指标不可用"));
            metrics.add(metric("criticalHandled", "本窗已处置危急值", null, "项", "event-window", "unavailable",
                    false, asOfText, null, null, "危急值查询失败，指标不可用"));
        }
        metrics.add(metric("pendingTasks", "未完成待办", null, "项", "current", "unavailable", false, asOfText,
                null, null, "待办数据源未接入"));
        metrics.add(metric("keyFlagged", "重点交班（人工标记）", null, "人", "current", "unavailable", false, asOfText,
                null, null, "人工重点标记数据源未接入；请使用“重点关注（规则生成）”"));

        // 9. 快照与下钻
        OverviewSnapshot snapshot = new OverviewSnapshot();
        snapshot.setSnapshotId(UUID.randomUUID().toString().replace("-", ""));
        snapshot.setAsOf(asOfText);
        snapshot.setEventFrom(eventFrom);
        snapshot.setNewAdmitFrom(newAdmitWindow[0]);
        snapshot.setNewAdmitTo(newAdmitWindow[1]);
        snapshot.setEventTo(eventTo);
        snapshot.setScope(resolveScope(normalized));
        snapshot.setMetrics(metrics);
        snapshot.setGroups(groups);
        snapshot.setPatients(patients);
        snapshot.setDepartures(departures);
        snapshot.setChanges(changes);
        snapshot.setEventWindowPreset(preset);
        snapshot.setEventWindowLabel(windowLabel);

        Map<String, List<String>> metricPatientIds = new HashMap<>();
        metricPatientIds.put("inDept", patients.stream().filter(p -> !Boolean.TRUE.equals(p.getOpo()))
                .map(OverviewPatient::getId).collect(Collectors.toList()));
        metricPatientIds.put("opoOccupied", patients.stream().filter(p -> Boolean.TRUE.equals(p.getOpo()))
                .map(OverviewPatient::getId).collect(Collectors.toList()));
        metricPatientIds.put("ventilator", ventilatorIds);
        metricPatientIds.put("fallHigh", fallHighIds);
        metricPatientIds.put("pressureHigh", pressureHighIds);
        metricPatientIds.put("newAdmissions", newInDeptIds);
        metricPatientIds.put("attention", attentionIds);
        metricPatientIds.put("surgery", patients.stream()
                .filter(p -> !Boolean.TRUE.equals(p.getOpo()) && p.getSurgeryAdmission())
                .map(OverviewPatient::getId).collect(Collectors.toList()));
        metricPatientIds.put("transferIn", patients.stream()
                .filter(p -> !Boolean.TRUE.equals(p.getOpo()) && p.getTransferIn())
                .map(OverviewPatient::getId).collect(Collectors.toList()));
        metricPatientIds.put("pipeHigh", highIds(patients, OverviewPatient::getPipeLevel));
        metricPatientIds.put("nutritionHigh", highIds(patients, OverviewPatient::getNutritionLevel));
        metricPatientIds.put("vteHigh", highIds(patients, OverviewPatient::getVteLevel));
        metricPatientIds.put("fallUnassessed", unassessedIds(patients, OverviewPatient::getFallLevel));
        metricPatientIds.put("pressureUnassessed", unassessedIds(patients, OverviewPatient::getPressureLevel));
        metricPatientIds.put("pipeUnassessed", unassessedIds(patients, OverviewPatient::getPipeLevel));
        metricPatientIds.put("nutritionUnassessed", unassessedIds(patients, OverviewPatient::getNutritionLevel));
        metricPatientIds.put("vteUnassessed", unassessedIds(patients, OverviewPatient::getVteLevel));
        metricPatientIds.put("criticalPending", criticalPendingIds);
        metricPatientIds.put("criticalCarried", criticalCarriedIds);
        metricPatientIds.put("criticalHandled", criticalHandledIds);
        snapshot.setMetricPatientIds(metricPatientIds);

        Map<String, List<String>> metricDepartureIds = new HashMap<>();
        metricDepartureIds.put("transferred", transferredIds);
        metricDepartureIds.put("discharged", dischargedIds);
        metricDepartureIds.put("died", diedIds);
        metricDepartureIds.put("departedUnknown", departedUnknownIds);
        metricDepartureIds.put("newAdmissions", newDepartedIds);
        snapshot.setMetricDepartureIds(metricDepartureIds);

        qualityNotes.add("登录鉴权未接入：当前为只读展示，正式使用前需完成鉴权联调");
        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("overall", qualityNotes.isEmpty() ? "ok" : "degraded");
        quality.put("notes", qualityNotes);
        quality.put("eventWindow", formatTime(eventFrom) + " ~ " + formatTime(eventTo) + "（含起点不含终点）");
        quality.put("eventWindowLabel", windowLabel);
        quality.put("changesTotal", changesTotal);
        quality.put("changesReturned", changes.size());
        quality.put("changesTruncated", changesTotal > changes.size());
        snapshot.setQuality(quality);
        snapshot.setRefreshSeconds(refreshSeconds);
        snapshot.setLongStayDays(cardDetailService.getLongStayDays());
        snapshot.setIoWindowStart(formatTime(ioWindow[0]));
        snapshot.setIoWindowEnd(formatTime(ioWindow[1]));
        snapshot.setNightWindowStart(formatTime(nightWindow[0]));
        snapshot.setNightWindowEnd(formatTime(nightWindow[1]));
        snapshot.setBeds(beds.stream()
                .map(b -> new com.patientcard.patient_card_backend.model.overview.BedSlot(
                        b.getHisName(), b.getShowName()))
                .collect(Collectors.toList()));

        cacheSnapshot(snapshot);
        return snapshot;
    }

    public OverviewSnapshot getSnapshot(String snapshotId) {
        if (snapshotId == null) {
            return null;
        }
        CacheEntry entry = snapshotCache.get(snapshotId);
        if (entry == null) {
            return null;
        }
        if (entry.expireAt < System.currentTimeMillis()) {
            snapshotCache.remove(snapshotId);
            return null;
        }
        return entry.snapshot;
    }

    public OverviewPatient getPatientFromSnapshot(OverviewSnapshot snapshot, String patientId) {
        if (snapshot == null || snapshot.getPatients() == null) {
            return null;
        }
        return snapshot.getPatients().stream()
                .filter(p -> patientId.equals(p.getId()))
                .findFirst().orElse(null);
    }

    /**
     * @return pid → deviceID（活跃呼吸机绑定；deviceID 缺失时 value 为 null，仍计为绑定）
     *         查询失败返回 null（调用方按“指标不可用”处理，不冒充 0）
     */
    private Map<String, String> findActiveVentBinds(Set<String> ids, Set<String> hisPids, Date asOf, List<String> qualityNotes) {
        Map<String, String> result = new HashMap<>();
        if (ids.isEmpty()) {
            return result;
        }
        Set<String> candidates = new HashSet<>(ids);
        candidates.addAll(hisPids);
        int unparseable = 0;
        try {
            Query query = new Query(Criteria.where("pid").in(candidates));
            List<Document> binds = mongoTemplate.find(query, Document.class, deviceBindCollection);
            for (Document bind : binds) {
                if (hasTypeFilter() && !typeMatches(bind)) {
                    continue;
                }
                Date bindTime = toDate(bind.get("bindTime"));
                if (bindTime != null && bindTime.after(asOf)) continue; // 未来绑定不算在用
                Object raw = bind.get(ventilatorUnbindField);
                Object deviceID = bind.get("deviceID");
                String pid = String.valueOf(bind.get("pid"));
                String device = isBlankValue(deviceID) ? null : String.valueOf(deviceID);
                if (isBlankValue(raw)) {
                    // 无解绑时间 = 未解绑
                    result.put(pid, device);
                    continue;
                }
                Date unbindAt = toDate(raw);
                if (unbindAt == null) {
                    unparseable++;
                    continue;
                }
                if (unbindAt.after(asOf)) {
                    result.put(pid, device);
                }
            }
        } catch (Exception ex) {
            qualityNotes.add("呼吸机设备记录查询失败，呼吸机指标暂不可用");
            return null;
        }
        if (unparseable > 0) {
            qualityNotes.add("呼吸机解绑时间无法解析 " + unparseable + " 条，未计入呼吸机");
        }
        return result;
    }

    /**
     * 床旁呼吸模式采集（bedside，code ∈ mode-codes）：
     * - modes：pid → 最新非空 strVal（不限时间窗，仅表示“采集到过的最新模式”）；
     * - recentPids：采集窗（capture-window-hours，按 asOf 回溯）内有任意采集记录的 pid。
     *   固定呼吸机不进 deviceBind，靠 recentPids 并入“呼吸机在用”。
     * @return 查询失败返回 null（调用方退回仅 deviceBind 口径并记质量说明）
     */
    private VentCaptureInfo findVentCaptures(Set<String> candidates, Date asOf, List<String> qualityNotes) {
        VentCaptureInfo info = new VentCaptureInfo();
        Set<String> modeCodes = Arrays.stream(ventilatorModeCodesRaw.split(","))
                .map(String::trim).filter(v -> !v.isEmpty()).collect(Collectors.toSet());
        if (candidates.isEmpty() || modeCodes.isEmpty()) {
            return info;
        }
        Date windowStart = new Date(asOf.getTime() - ventilatorCaptureWindowHours * 3600_000L);
        try {
            // 最新非空模式：只取采集时效窗内且不晚于当前时刻的采集，未来采集不算，过期模式不展示
            Criteria modeBase = Criteria.where("pid").in(candidates)
                    .and("code").in(modeCodes).and("valid").is(true)
                    .and("strVal").nin("", null)
                    .and("time").gte(windowStart).lte(asOf);
            Aggregation agg = Aggregation.newAggregation(
                    Aggregation.match(modeBase),
                    Aggregation.sort(Sort.Direction.DESC, "time"),
                    Aggregation.group("pid").first("strVal").as("mode").first("time").as("modeTime"));
            for (Document d : mongoTemplate.aggregate(agg, bedsideCollection, Document.class)) {
                Object pid = d.get("_id");
                Object mode = d.get("mode");
                if (pid != null && !isBlankValue(mode)) {
                    info.modes.put(String.valueOf(pid), String.valueOf(mode).trim());
                    Date modeTime = toDate(d.get("modeTime"));
                    if (modeTime != null) info.modeTimes.put(String.valueOf(pid), modeTime);
                }
            }
            // 采集窗内在用：窗口内有任意有效采集 → 视为呼吸机在用（覆盖固定呼吸机）
            Criteria activeBase = Criteria.where("pid").in(candidates)
                    .and("code").in(modeCodes).and("valid").is(true)
                    .and("time").gte(windowStart).lte(asOf);
            Query activeQuery = new Query(activeBase);
            activeQuery.fields().include("pid");
            for (Document d : mongoTemplate.find(activeQuery, Document.class, bedsideCollection)) {
                Object pid = d.get("pid");
                if (pid != null) {
                    info.recentPids.add(String.valueOf(pid));
                }
            }
        } catch (Exception ex) {
            qualityNotes.add("呼吸模式采集查询失败，本次呼吸机仅按设备绑定统计");
            return null;
        }
        return info;
    }

    /** 呼吸模式采集结果：pid → 时效窗内最新非空模式及采集时间；采集窗内在用的 pid 集合 */
    private static class VentCaptureInfo {
        final Map<String, String> modes = new HashMap<>();
        final Map<String, Date> modeTimes = new HashMap<>();
        final Set<String> recentPids = new HashSet<>();
    }

    private List<DepartureEvent> findDepartures(String deptCode, Date from, Date to,
                                                Map<String, Document> opoMarks,
                                                List<String> qualityNotes) {
        List<DepartureEvent> events = new ArrayList<>();
        if (departureTimeFields == null) {
            departureTimeFields = Arrays.stream(departureTimeFieldsRaw.split(","))
                    .map(String::trim).filter(v -> !v.isEmpty()).toArray(String[]::new);
        }
        if (departureTimeFields.length == 0) {
            qualityNotes.add("离科事件时间未配置，转出/出院/死亡暂不可用");
            return events;
        }
        try {
            List<Criteria> branches = new ArrayList<>();
            for (String field : departureTimeFields) {
                branches.add(Criteria.where(field).gte(from).lt(to));
            }
            branches.add(Criteria.where("deathTime").gte(from).lt(to));
            Criteria criteria = Criteria.where("deptCode").is(deptCode)
                    .and("status").ne("admitted")
                    .andOperator(new Criteria().orOperator(branches.toArray(new Criteria[0])));
            List<Document> docs = mongoTemplate.find(new Query(criteria), Document.class, patientCollection);
            for (Document doc : docs) {
                if ("admitted".equals(doc.getString("status"))) continue;
                DepartureEvent event = new DepartureEvent();
                event.setId(valueAsId(doc.get("_id")));
                event.setBed(doc.getString("hisBed"));
                event.setName(doc.getString("name"));
                event.setAdmissionTime(doc.getDate("icuAdmissionTime"));
                event.setOpo(OpoMarkService.markAppliesTo(
                        opoMarks == null ? null : opoMarks.get(event.getId()),
                        doc.getString("hisPid"), event.getAdmissionTime()));
                Date deathTime = doc.getDate("deathTime");
                boolean deathInWindow = deathTime != null
                        && !deathTime.before(from) && deathTime.before(to);
                String dischargedType = doc.getString("dischargedType");
                // 事件时间用命中窗的字段：死亡用死亡时间，其余用第一个落在窗内的离科时间
                Date hitTime = null;
                for (String field : departureTimeFields) {
                    Date value = toDate(doc.get(field));
                    if (value != null && !value.before(from) && value.before(to)) {
                        hitTime = value;
                        break;
                    }
                }
                if (deathInWindow) {
                    event.setType("died");
                    event.setTypeLabel("死亡");
                    event.setTime(deathTime);
                } else if (dischargedType != null && dischargedType.contains("转")) {
                    event.setType("transferred");
                    event.setTypeLabel("转出");
                    event.setTime(hitTime);
                } else if (dischargedType != null && (dischargedType.contains("出院")
                        || dischargedType.contains("离院") || dischargedType.contains("回家"))) {
                    event.setType("discharged");
                    event.setTypeLabel("出院");
                    event.setTime(hitTime);
                } else {
                    event.setType("departedUnknown");
                    event.setTypeLabel("离科（方式未明）");
                    event.setTime(hitTime);
                }
                if (event.getTime() == null) continue;
                event.setSourceType(blankToNull(dischargedType));
                events.add(event);
            }
            if (!events.isEmpty()) {
                qualityNotes.add("离科分类按死亡时间与离院方式判定，口径待院内核实");
            }
        } catch (Exception ex) {
            qualityNotes.add("离科事件查询失败，转出/出院/死亡暂不可用");
        }
        events.sort(Comparator.comparing(DepartureEvent::getTime,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return events;
    }

    /** 在科人数与 其他人数拆分：[0]=非其他 在科，[1]=OPO。 */
    static int[] splitInDeptAndOpo(List<OverviewPatient> patients) {
        int opo = 0;
        for (OverviewPatient p : patients) {
            if (Boolean.TRUE.equals(p.getOpo())) opo++;
        }
        return new int[]{patients.size() - opo, opo};
    }

    static final String OPO_GROUP = "其他";

    static List<GroupSummary> buildGroups(List<OverviewPatient> patients) {
        Map<String, List<OverviewPatient>> byGroup = new LinkedHashMap<>();
        for (OverviewPatient p : patients) {
            // OPO 不进医疗组计数，单独成组展示（交班清单仍保留）
            String key = Boolean.TRUE.equals(p.getOpo()) ? OPO_GROUP
                    : p.getMedicalGroup() == null ? UNGROUPED : p.getMedicalGroup();
            byGroup.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
        }
        List<GroupSummary> groups = new ArrayList<>();
        for (Map.Entry<String, List<OverviewPatient>> entry : byGroup.entrySet()) {
            GroupSummary g = new GroupSummary();
            g.setGroupName(entry.getKey());
            List<OverviewPatient> list = entry.getValue();
            g.setCount(list.size());
            g.setDoctors(list.stream().map(OverviewPatient::getBedDoctor)
                    .filter(Objects::nonNull).distinct().sorted().collect(Collectors.toList()));
            g.setVentilatorCount((int) list.stream().filter(p -> Boolean.TRUE.equals(p.getVentilator())).count());
            g.setFallHighCount((int) list.stream().filter(p -> "high".equals(p.getFallLevel())).count());
            g.setPressureHighCount((int) list.stream().filter(p -> "high".equals(p.getPressureLevel())).count());
            g.setPatientIds(list.stream().map(OverviewPatient::getId).collect(Collectors.toList()));
            groups.add(g);
        }
        groups.sort(Comparator.comparing((GroupSummary g) ->
                        OPO_GROUP.equals(g.getGroupName()) ? 2 : UNGROUPED.equals(g.getGroupName()) ? 1 : 0)
                .thenComparing(GroupSummary::getGroupName));
        return groups;
    }

    private void applyLevel(OverviewPatient p, String which, RiskAssessment risk, Date asOf) {
        String level = risk == null ? "none" : (risk.getLevel() == null ? "unknown" : risk.getLevel());
        boolean stale = risk != null && PatientRiskService.isStale(risk.getAssessTime(), asOf);
        switch (which) {
            case "fall":
                p.setFallLevel(level);
                p.setFallStale(risk == null ? null : stale);
                if (risk != null) {
                    p.setFallResult(risk.getResult());
                    p.setFallScore(risk.getScore());
                    p.setFallAssessTime(risk.getAssessTime());
                }
                break;
            case "pressure":
                p.setPressureLevel(level);
                p.setPressureStale(risk == null ? null : stale);
                if (risk != null) {
                    p.setPressureResult(risk.getResult());
                    p.setPressureScore(risk.getScore());
                    p.setPressureAssessTime(risk.getAssessTime());
                }
                break;
            case "pipe":
                p.setPipeLevel(level);
                p.setPipeStale(risk == null ? null : stale);
                if (risk != null) {
                    p.setPipeResult(risk.getResult());
                    p.setPipeAssessTime(risk.getAssessTime());
                }
                break;
            case "nutrition":
                p.setNutritionLevel(level);
                p.setNutritionStale(risk == null ? null : stale);
                if (risk != null) {
                    p.setNutritionResult(risk.getResult());
                    p.setNutritionAssessTime(risk.getAssessTime());
                }
                break;
            default:
                break;
        }
    }

    /** 已评估 = 有明确等级（高/中/低）；未评估与未知等级都计入 unknown。 */
    static boolean isAssessed(String level) {
        return "high".equals(level) || "medium".equals(level) || "low".equals(level);
    }

    private MetricValue riskMetric(String key, String label, int high, int assessed, int unassessed,
                                   int stale, boolean opoAvailable, String asOf, String note) {
        String quality = (unassessed > 0 || stale > 0 || !opoAvailable) ? "partial" : "ok";
        String fullNote = note + "；已评估 " + assessed + " 人，未评估/未知 " + unassessed
                + " 人（未评估≠低风险）" + (stale > 0 ? "；评估已过期 " + stale + " 人" : "");
        return metric(key, label, high, "人", "current", quality, true, asOf,
                assessed, unassessed, fullNote);
    }

    private MetricValue unassessedMetric(String key, String label, int assessed, int unassessed,
                                         boolean opoAvailable, String asOf) {
        return metric(key, label, unassessed, "人", "current",
                opoAvailable ? "ok" : "partial", true, asOf, assessed, unassessed,
                "不含「其他」标记患者；含未评估与等级未知，未评估≠低风险");
    }

    private List<String> highIds(List<OverviewPatient> patients, java.util.function.Function<OverviewPatient, String> getter) {
        return patients.stream()
                .filter(p -> !Boolean.TRUE.equals(p.getOpo()) && "high".equals(getter.apply(p)))
                .map(OverviewPatient::getId).collect(Collectors.toList());
    }

    private List<String> unassessedIds(List<OverviewPatient> patients,
                                       java.util.function.Function<OverviewPatient, String> getter) {
        return patients.stream()
                .filter(p -> !Boolean.TRUE.equals(p.getOpo()) && !isAssessed(getter.apply(p)))
                .map(OverviewPatient::getId).collect(Collectors.toList());
    }

    private MetricValue metric(String key, String label, Integer value, String unit, String timeBasis,
                               String quality, boolean drill, String asOf,
                               Integer known, Integer unknown, String note) {
        MetricValue m = new MetricValue();
        m.setMetricKey(key);
        m.setLabel(label);
        m.setValue(value);
        m.setUnit(unit);
        m.setTimeBasis(timeBasis);
        m.setQualityStatus(quality);
        m.setDrilldownAvailable(drill);
        m.setAsOf(asOf);
        m.setKnownCount(known);
        m.setUnknownCount(unknown);
        m.setNotApplicableCount(0);
        if (known != null && unknown != null) {
            int total = known + unknown;
            m.setCoverage(total == 0 ? null : Math.round(known * 1000.0 / total) / 1000.0);
        }
        m.setNote(note);
        return m;
    }

    /** 单位为“项”的指标另注涉及人数，避免“6 项”被读成“6 人” */
    private static MetricValue withAffected(MetricValue m, int affected) {
        m.setAffectedPatientCount(affected);
        if (m.getNote() != null && !m.getNote().isEmpty()) {
            m.setNote(m.getNote() + "；涉及 " + affected + " 人");
        }
        return m;
    }

    private void cacheSnapshot(OverviewSnapshot snapshot) {
        long now = System.currentTimeMillis();
        snapshotCache.entrySet().removeIf(e -> e.getValue().expireAt < now);
        snapshotCache.put(snapshot.getSnapshotId(),
                new CacheEntry(snapshot, now + snapshotTtlSeconds * 1000L));
    }

    private boolean hasTypeFilter() {
        return ventilatorTypeField != null && !ventilatorTypeField.trim().isEmpty();
    }

    private boolean typeMatches(Document bind) {
        Object value = bind.get(ventilatorTypeField);
        if (value == null) {
            return false;
        }
        String actual = String.valueOf(value).trim();
        return Arrays.stream(ventilatorTypeValues.split(","))
                .map(String::trim)
                .anyMatch(v -> v.equalsIgnoreCase(actual));
    }

    /** 查询失败返回 null（与空配置区分，调用方按不可用展示，不显 0 张）。 */
    private List<ConfigBed> safeBeds(String deptCode) {
        try {
            return configBedRepository.findByDeptCode(deptCode);
        } catch (Exception ex) {
            return null;
        }
    }

    static List<ConfigBed> dedupeBeds(List<ConfigBed> beds, List<String> qualityNotes) {
        Map<String, ConfigBed> byKey = new LinkedHashMap<>();
        int duplicates = 0;
        for (ConfigBed bed : beds) {
            String key = bedKey(bed.getHisName());
            if (key.isEmpty()) key = bedKey(bed.getShowName());
            if (key.isEmpty()) continue;
            if (byKey.putIfAbsent(key, bed) != null) duplicates++;
        }
        if (duplicates > 0 && qualityNotes != null) {
            qualityNotes.add("床位配置有重复 " + duplicates + " 张，已去重计数");
        }
        return new ArrayList<>(byKey.values());
    }

    /**
     * 床号归一键：保留完整床号只去前导零与分隔符，1A 与 1B、A01 与 B01 不碰撞；
     * 01 与 1、01A 与 1A 视为同一张床。
     */
    static String bedKey(String value) {
        if (value == null) return "";
        String text = value.trim().toUpperCase().replaceAll("[\\s\\-_]", "");
        if (text.isEmpty()) return "";
        java.util.regex.Matcher numeric = java.util.regex.Pattern.compile("^0*(\\d+)(.*)$").matcher(text);
        if (numeric.matches()) {
            return numeric.group(1) + numeric.group(2);
        }
        java.util.regex.Matcher alphaNumeric = java.util.regex.Pattern.compile("^([A-Z]+)0*(\\d+)$").matcher(text);
        if (alphaNumeric.matches()) {
            return alphaNumeric.group(1) + alphaNumeric.group(2);
        }
        return text;
    }

    /** 同一住院标识多条在科记录去重：保留入科时间最新一条，并记质量说明。 */
    static List<Document> dedupeAdmitted(List<Document> docs, List<String> qualityNotes) {
        Map<String, Document> byHisPid = new LinkedHashMap<>();
        List<Document> result = new ArrayList<>();
        int duplicates = 0;
        for (Document doc : docs) {
            String hisPid = doc.getString("hisPid");
            if (hisPid == null || hisPid.trim().isEmpty()) {
                result.add(doc);
                continue;
            }
            String key = hisPid.trim();
            Document prev = byHisPid.get(key);
            if (prev == null) {
                byHisPid.put(key, doc);
                result.add(doc);
            } else {
                duplicates++;
                Date prevTime = prev.getDate("icuAdmissionTime");
                Date time = doc.getDate("icuAdmissionTime");
                if (time != null && (prevTime == null || time.after(prevTime))) {
                    result.set(result.indexOf(prev), doc);
                    byHisPid.put(key, doc);
                }
            }
        }
        if (duplicates > 0 && qualityNotes != null) {
            qualityNotes.add("同一患者在科记录重复 " + duplicates + " 条，已去重计数");
        }
        return result;
    }

    static String normalizeGender(Object raw) {
        if (raw == null) return null;
        String text = String.valueOf(raw).trim();
        if (text.equals("男") || text.equalsIgnoreCase("Male") || text.equalsIgnoreCase("M") || text.equals("1")) {
            return "男";
        }
        if (text.equals("女") || text.equalsIgnoreCase("Female") || text.equalsIgnoreCase("F") || text.equals("2")) {
            return "女";
        }
        return null;
    }

    public static Date[] defaultEventWindow(Date now) {
        ZonedDateTime zdt = ZonedDateTime.ofInstant(now.toInstant(), HOSPITAL_ZONE);
        LocalDate start = zdt.toLocalDate();
        if (zdt.toLocalTime().isBefore(LocalTime.of(8, 0))) {
            start = start.minusDays(1);
        }
        ZonedDateTime from = start.atTime(8, 0).atZone(HOSPITAL_ZONE);
        return new Date[]{Date.from(from.toInstant()), now};
    }

    /**
     * 新收标识窗口：[昨日 08:00, 今日 08:00)（按医院时区的自然日）。
     * 8 点前打开时窗口终点在未来，凌晨收的病人也会立即标识，正好供当天早交班使用。
     */
    public static Date[] newAdmissionWindow(Date now) {
        ZonedDateTime zdt = ZonedDateTime.ofInstant(now.toInstant(), HOSPITAL_ZONE);
        ZonedDateTime to = zdt.toLocalDate().atTime(8, 0).atZone(HOSPITAL_ZONE);
        ZonedDateTime from = to.minusDays(1);
        return new Date[]{Date.from(from.toInstant()), Date.from(to.toInstant())};
    }

    /** 交班窗口内入科且实际入科未超过 24 小时才显示卡头提示。 */
    public static boolean isNewAdmission24h(Date admittedAt, Date now) {
        if (admittedAt == null || now == null || admittedAt.after(now)) return false;
        Date[] window = newAdmissionWindow(now);
        return !admittedAt.before(window[0]) && admittedAt.before(window[1])
                && now.getTime() - admittedAt.getTime() <= 24L * 60 * 60 * 1000;
    }

    private static int sumInt(List<OverviewPatient> patients,
                              java.util.function.Function<OverviewPatient, Integer> getter) {
        int total = 0;
        for (OverviewPatient p : patients) {
            Integer value = getter.apply(p);
            if (value != null) {
                total += value;
            }
        }
        return total;
    }

    /** 归一化客户端事件窗口径；未知取值返回 null，交由默认分支处理 */
    private static String normalizePreset(String raw) {
        if (raw == null) return null;
        String v = raw.trim();
        if ("prevShift".equalsIgnoreCase(v) || "previousShift".equalsIgnoreCase(v)
                || "上一班".equals(v)) {
            return "prevShift";
        }
        if ("last24h".equalsIgnoreCase(v) || "last24H".equals(v) || "24h".equalsIgnoreCase(v)
                || "最近24小时".equals(v) || "最近 24 小时".equals(v)) {
            return "last24h";
        }
        return null;
    }

    public static Date parseDate(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Date.from(java.time.Instant.parse(value));
        } catch (Exception ignored) {
            // fall through
        }
        String[] patterns = {"yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss"};
        for (String pattern : patterns) {
            try {
                return Date.from(java.time.LocalDateTime.parse(value,
                                DateTimeFormatter.ofPattern(pattern))
                        .atZone(HOSPITAL_ZONE).toInstant());
            } catch (Exception ignored) {
                // try next
            }
        }
        return null;
    }

    private static Date firstDate(Document doc, String[] fields) {
        for (String field : fields) {
            Date value = toDate(doc.get(field));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Date toDate(Object raw) {
        if (raw instanceof Date) {
            return (Date) raw;
        }
        if (raw instanceof Number) {
            return new Date(((Number) raw).longValue());
        }
        if (raw instanceof String && !((String) raw).trim().isEmpty()) {
            String text = ((String) raw).trim();
            try {
                return Date.from(java.time.Instant.parse(text));
            } catch (Exception ignored) {
                // fall through
            }
            for (String pattern : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd"}) {
                try {
                    return Date.from(java.time.LocalDateTime.parse(text,
                                    DateTimeFormatter.ofPattern(pattern))
                            .atZone(HOSPITAL_ZONE).toInstant());
                } catch (Exception ignored) {
                    // try next
                }
            }
        }
        return null;
    }

    private static boolean isBlankValue(Object raw) {
        if (raw == null) {
            return true;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text);
    }

    private static int bedSortValue(String value) {
        String digits = value == null ? "" : value.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return Integer.MAX_VALUE;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return Integer.MAX_VALUE;
        }
    }

    private static Integer calcAge(Date birthday, Date asOf) {
        if (birthday == null || asOf == null || birthday.after(asOf)) {
            return null;
        }
        LocalDate birth = birthday.toInstant().atZone(HOSPITAL_ZONE).toLocalDate();
        LocalDate today = asOf.toInstant().atZone(HOSPITAL_ZONE).toLocalDate();
        int age = today.getYear() - birth.getYear();
        if (today.getMonthValue() < birth.getMonthValue()
                || (today.getMonthValue() == birth.getMonthValue() && today.getDayOfMonth() < birth.getDayOfMonth())) {
            age--;
        }
        return age < 0 ? null : age;
    }

    /**
     * 入科天数：按自然日、含当天计。当天入科 = 1 天。
     */
    private static Integer calendarDaysInclusive(Date asOf, Date admission) {
        if (asOf == null || admission == null || admission.after(asOf)) {
            return null;
        }
        LocalDate asOfDay = ZonedDateTime.ofInstant(asOf.toInstant(), HOSPITAL_ZONE).toLocalDate();
        LocalDate admitDay = ZonedDateTime.ofInstant(admission.toInstant(), HOSPITAL_ZONE).toLocalDate();
        long days = java.time.temporal.ChronoUnit.DAYS.between(admitDay, asOfDay) + 1;
        return (int) Math.max(1, days);
    }

    private static String valueAsId(Object value) {
        if (value instanceof ObjectId) {
            return ((ObjectId) value).toHexString();
        }
        return value == null ? null : String.valueOf(value);
    }

    private static String blankToNull(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private static String normalize(String deptCode) {
        return deptCode == null ? "" : deptCode.trim();
    }

    private static String formatTime(Date date) {
        if (date == null) {
            return null;
        }
        ZonedDateTime zdt = ZonedDateTime.ofInstant(date.toInstant(), HOSPITAL_ZONE);
        return zdt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static final class CacheEntry {
        final OverviewSnapshot snapshot;
        final long expireAt;

        CacheEntry(OverviewSnapshot snapshot, long expireAt) {
            this.snapshot = snapshot;
            this.expireAt = expireAt;
        }
    }
}
