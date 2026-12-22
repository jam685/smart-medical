package com.hospital.smartmedical.module.prescription.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hospital.smartmedical.common.enums.Role;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.ai.agent.check.DiagnosisConfirmation;
import com.hospital.smartmedical.module.ai.agent.check.DiagnosisConfirmationService;
import com.hospital.smartmedical.module.doctor.mapper.DoctorMapper;
import com.hospital.smartmedical.module.onlineconsult.entity.OnlineConsultRecord;
import com.hospital.smartmedical.module.onlineconsult.mapper.OnlineConsultRecordMapper;
import com.hospital.smartmedical.module.patient.mapper.PatientMapper;
import com.hospital.smartmedical.module.prescription.entity.Prescription;
import com.hospital.smartmedical.module.prescription.mapper.PrescriptionMapper;
import com.hospital.smartmedical.module.prescription.service.PrescriptionService;
import com.hospital.smartmedical.module.prescription.vo.PrescriptionVO;
import com.hospital.smartmedical.module.visit.entity.Visit;
import com.hospital.smartmedical.module.visit.mapper.VisitMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 处方业务服务实现。
 *
 * <p>V1.3 处方表与明细表合并：一份处方多个药品明细 = 同一 prescription_no 的多行记录。
 * RX-01 生成 prescription_no 后逐条插入；RX-02/RX-03 按就诊/按医生查询并分组返回。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrescriptionServiceImpl implements PrescriptionService {

    /** 处方表 Mapper */
    private final PrescriptionMapper prescriptionMapper;
    /** 就诊进度 Mapper：校验就诊归属 */
    private final VisitMapper visitMapper;
    /** 医生 Mapper：联查医生姓名 */
    private final DoctorMapper doctorMapper;
    /** 患者 Mapper：联查患者姓名 */
    private final PatientMapper patientMapper;
    /** 处方门禁：已进入检查评估流程的患者必须有医生确认诊断 */
    private final DiagnosisConfirmationService diagnosisConfirmationService;
    /** 在线问诊 Mapper：在线问诊直接开方时校验问诊归属 */
    private final OnlineConsultRecordMapper onlineConsultRecordMapper;

    /** 处方编号前缀 */
    private static final String RX_PREFIX = "RX";

    /**
     * 生成处方编号：RX + yyyyMMddHHmmssSSS（Demo 唯一性足够）。
     */
    private String genPrescriptionNo() {
        return RX_PREFIX + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS"));
    }

    /**
     * 解析患者-医生当前就诊（最新一条且状态为 IN_PROGRESS / FINISHED）。
     *
     * <p>与在线问诊 chatEnabled 的口径保持一致：在线问诊只有在该就诊已接诊后才能进行，
     * 因此在线问诊开方应归属于这次就诊，防止「在线问诊已开方、接诊管理还能再开」。</p>
     */
    private Visit currentVisitFor(Long patientId, Long doctorId) {
        if (patientId == null || doctorId == null) {
            return null;
        }
        Visit visit = visitMapper.selectOne(new LambdaQueryWrapper<Visit>()
                .eq(Visit::getPatientId, patientId)
                .eq(Visit::getDoctorId, doctorId)
                .orderByDesc(Visit::getCreatedAt)
                .orderByDesc(Visit::getId)
                .last("LIMIT 1"));
        if (visit == null) {
            return null;
        }
        String status = visit.getStatus();
        if ("IN_PROGRESS".equalsIgnoreCase(status) || "FINISHED".equalsIgnoreCase(status)) {
            return visit;
        }
        return null;
    }

    /** 该就诊是否已开具过处方 */
    private boolean hasPrescriptionForVisit(Long visitId) {
        if (visitId == null) {
            return false;
        }
        Long count = prescriptionMapper.selectCount(new LambdaQueryWrapper<Prescription>()
                .eq(Prescription::getVisitId, visitId));
        return count != null && count > 0;
    }

    /** 该在线问诊是否已开具过处方 */
    private boolean hasPrescriptionForConsult(Long consultId) {
        if (consultId == null) {
            return false;
        }
        Long count = prescriptionMapper.selectCount(new LambdaQueryWrapper<Prescription>()
                .eq(Prescription::getConsultId, consultId));
        return count != null && count > 0;
    }

    /**
     * 将一组同一 prescription_no 的处方行记录组装为 VO（带姓名）。
     */
    private PrescriptionVO buildVo(List<Prescription> rows) {
        Long patientId = rows.get(0).getPatientId();
        Long doctorId = rows.get(0).getDoctorId();
        String patientName = patientId == null ? null : patientMapper.selectById(patientId).getRealName();
        String doctorName = doctorId == null ? null : doctorMapper.selectById(doctorId).getRealName();
        return PrescriptionVO.of(rows, patientName, doctorName);
    }

    /**
     * 创建处方（RX-01）。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public PrescriptionVO createPrescription(Long visitId, String diagnosis, String advice,
                                              List<PrescriptionVO.Item> items, Long userId, Role role) {
        // 权限：仅医生/管理员可开方
        if (role != Role.DOCTOR && role != Role.ADMIN) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        // 校验就诊存在
        Visit visit = visitMapper.selectById(visitId);
        if (visit == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        // 医生只能给本人接诊的患者开方
        if (role == Role.DOCTOR && !visit.getDoctorId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        // 防重复：同一就诊只能有一张处方（无论处方来自接诊管理还是在线问诊检查闭环）
        if (hasPrescriptionForVisit(visitId)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "该就诊已开具处方，请勿重复开具");
        }
        // 处方门禁：进入过新检查评估流程的患者，必须先由医生确认诊断
        DiagnosisConfirmation confirmedDiagnosis = null;
        if (role == Role.DOCTOR) {
            confirmedDiagnosis = diagnosisConfirmationService.assertPrescriptionAllowed(visit.getPatientId(), userId);
        }
        // 强制使用医生确认诊断：进入新检查评估流程后，处方诊断不再采用请求中的自由文本
        if (confirmedDiagnosis != null) {
            diagnosis = confirmedDiagnosis.getDiagnosis();
        }
        // 至少一种药品
        if (CollectionUtils.isEmpty(items)) {
            throw new BizException("处方至少包含一种药品");
        }

        String prescriptionNo = genPrescriptionNo();
        List<Prescription> rows = new ArrayList<>();
        for (PrescriptionVO.Item it : items) {
            Prescription p = new Prescription();
            p.setPrescriptionNo(prescriptionNo);
            p.setVisitId(visitId);
            p.setDiagnosisConfirmationId(confirmedDiagnosis == null ? null : confirmedDiagnosis.getId());
            p.setAppointmentId(visit.getAppointmentId());
            p.setPatientId(visit.getPatientId());
            p.setDoctorId(visit.getDoctorId());
            p.setDepartment(visit.getDepartment());
            p.setDiagnosis(diagnosis);
            p.setAdvice(advice);
            p.setStatus("ISSUED");
            p.setDrugName(it.getDrugName());
            p.setSpecification(it.getSpecification());
            p.setDosage(it.getDosage());
            p.setFrequency(it.getFrequency());
            p.setDays(it.getDays());
            p.setQuantity(it.getQuantity());
            p.setUsageMethod(it.getUsageMethod());
            p.setRemark(it.getRemark());
            p.setCreatedAt(LocalDateTime.now());
            p.setUpdatedAt(LocalDateTime.now());
            prescriptionMapper.insert(p);
            rows.add(p);
        }

        log.info("处方开具成功: prescriptionNo={}, visitId={}, doctorId={}, items={}",
                prescriptionNo, visitId, userId, rows.size());
        return buildVo(rows);
    }

    /**
     * 在线问诊直接开具处方（须已有医生确认诊断，诊断强制使用确认诊断）。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public PrescriptionVO createConsultPrescription(Long consultId, String advice,
                                                    List<PrescriptionVO.Item> items, Long userId, Role role) {
        if (role != Role.DOCTOR) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (consultId == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少问诊记录");
        }
        OnlineConsultRecord consult = onlineConsultRecordMapper.selectById(consultId);
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (!consult.getDoctorId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if ("CLOSED".equalsIgnoreCase(consult.getStatus())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "问诊已关闭，不能开具处方");
        }
        DiagnosisConfirmation confirmed = diagnosisConfirmationService.getLatestConfirmedForConsult(consultId);
        if (confirmed == null || !userId.equals(confirmed.getDoctorId())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "请先由接诊医生确认诊断后再开具处方");
        }
        if (CollectionUtils.isEmpty(items)) {
            throw new BizException("处方至少包含一种药品");
        }
        // 防重复：同一在线问诊 / 当前就诊只能有一张处方，避免与「接诊管理」入口重复开方
        if (hasPrescriptionForConsult(consultId)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "该问诊已开具处方，请勿重复开具");
        }
        Visit currentVisit = currentVisitFor(consult.getPatientId(), consult.getDoctorId());
        if (currentVisit != null && hasPrescriptionForVisit(currentVisit.getId())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "本次就诊已开具处方，请勿重复开具");
        }
        String finalAdvice = advice == null ? confirmed.getAdvice() : advice.trim();
        String prescriptionNo = genPrescriptionNo();
        List<Prescription> rows = new ArrayList<>();
        for (PrescriptionVO.Item it : items) {
            Prescription p = new Prescription();
            p.setPrescriptionNo(prescriptionNo);
            p.setConsultId(consultId);
            // 关联当前就诊：让接诊管理按 visit_id 能查到这张处方并只读展示
            p.setVisitId(currentVisit == null ? null : currentVisit.getId());
            p.setDiagnosisConfirmationId(confirmed.getId());
            p.setAppointmentId(currentVisit == null ? null : currentVisit.getAppointmentId());
            p.setPatientId(consult.getPatientId());
            p.setDoctorId(userId);
            p.setDepartment(consult.getDepartment());
            // 诊断强制取自医生确认诊断；医嘱可用医生本次填写（空则回退确认建议）
            p.setDiagnosis(confirmed.getDiagnosis());
            p.setAdvice(finalAdvice == null ? "" : finalAdvice);
            p.setStatus("ISSUED");
            p.setDrugName(it.getDrugName());
            p.setSpecification(it.getSpecification());
            p.setDosage(it.getDosage());
            p.setFrequency(it.getFrequency());
            p.setDays(it.getDays());
            p.setQuantity(it.getQuantity());
            p.setUsageMethod(it.getUsageMethod());
            p.setRemark(it.getRemark());
            p.setCreatedAt(LocalDateTime.now());
            p.setUpdatedAt(LocalDateTime.now());
            prescriptionMapper.insert(p);
            rows.add(p);
        }
        log.info("在线问诊处方开具成功: prescriptionNo={}, consultId={}, visitId={}, doctorId={}, confirmationId={}, items={}",
                prescriptionNo, consultId, currentVisit == null ? null : currentVisit.getId(), userId, confirmed.getId(), rows.size());
        return buildVo(rows);
    }

    /**
     * 按在线问诊查询处方列表（归属校验：患者本人 / 接诊医生本人 / 管理员）。
     */
    @Override
    public List<PrescriptionVO> listByConsult(Long consultId, Long userId, Role role) {
        OnlineConsultRecord consult = onlineConsultRecordMapper.selectById(consultId);
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (role == Role.PATIENT && !consult.getPatientId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (role == Role.DOCTOR && !consult.getDoctorId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (role != Role.PATIENT && role != Role.DOCTOR && role != Role.ADMIN) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        List<Prescription> list = prescriptionMapper.selectList(new LambdaQueryWrapper<Prescription>()
                .eq(Prescription::getConsultId, consultId)
                .orderByDesc(Prescription::getCreatedAt));
        Set<String> noSet = new LinkedHashSet<>();
        for (Prescription p : list) {
            noSet.add(p.getPrescriptionNo());
        }
        List<PrescriptionVO> result = new ArrayList<>();
        for (String no : noSet) {
            List<Prescription> rows = new ArrayList<>();
            for (Prescription p : list) {
                if (no.equals(p.getPrescriptionNo())) {
                    rows.add(p);
                }
            }
            result.add(buildVo(rows));
        }
        return result;
    }

    /**
     * 查询本次就诊/问诊的处方（在线问诊处方 + 当前就诊处方，按 prescription_no 去重）。
     *
     * <p>供检查评估面板展示与重复开方提示使用：如果医生先在接诊管理开方，再进入在线问诊，
     * 面板也能看到同一张处方，不会再次给出可开具入口。</p>
     */
    @Override
    public List<PrescriptionVO> listEncounterPrescriptions(Long consultId, Long userId, Role role) {
        OnlineConsultRecord consult = onlineConsultRecordMapper.selectById(consultId);
        if (consult == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (role == Role.PATIENT && !consult.getPatientId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (role == Role.DOCTOR && !consult.getDoctorId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (role != Role.PATIENT && role != Role.DOCTOR && role != Role.ADMIN) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        Visit currentVisit = currentVisitFor(consult.getPatientId(), consult.getDoctorId());
        LambdaQueryWrapper<Prescription> wrapper = new LambdaQueryWrapper<>();
        if (currentVisit != null) {
            wrapper.and(w -> w.eq(Prescription::getConsultId, consultId)
                    .or().eq(Prescription::getVisitId, currentVisit.getId()));
        } else {
            wrapper.eq(Prescription::getConsultId, consultId);
        }
        wrapper.orderByDesc(Prescription::getCreatedAt);
        List<Prescription> list = prescriptionMapper.selectList(wrapper);
        Set<String> noSet = new LinkedHashSet<>();
        for (Prescription p : list) {
            noSet.add(p.getPrescriptionNo());
        }
        List<PrescriptionVO> result = new ArrayList<>();
        for (String no : noSet) {
            List<Prescription> rows = new ArrayList<>();
            for (Prescription p : list) {
                if (no.equals(p.getPrescriptionNo())) {
                    rows.add(p);
                }
            }
            result.add(buildVo(rows));
        }
        return result;
    }

    /**
     * 按就诊 ID 查询处方（RX-02）。
     */
    @Override
    public PrescriptionVO getByVisitId(Long visitId, Long userId, Role role) {
        List<Prescription> list = prescriptionMapper.selectList(
                new LambdaQueryWrapper<Prescription>().eq(Prescription::getVisitId, visitId));
        if (list.isEmpty()) {
            return null;
        }
        Prescription first = list.get(0);
        // 归属校验：患者只能看本人处方，医生只能看本人开方
        if (role == Role.PATIENT && !first.getPatientId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (role == Role.DOCTOR && !first.getDoctorId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return buildVo(list);
    }

    /**
     * 按医生查询处方列表（RX-03）。
     */
    @Override
    public List<PrescriptionVO> listByDoctor(Long doctorId) {
        if (doctorId == null) {
            return Collections.emptyList();
        }
        List<Prescription> list = prescriptionMapper.selectList(
                new LambdaQueryWrapper<Prescription>()
                        .eq(Prescription::getDoctorId, doctorId)
                        .orderByDesc(Prescription::getCreatedAt));
        // 按 prescription_no 分组返回
        Set<String> noSet = new LinkedHashSet<>();
        for (Prescription p : list) {
            noSet.add(p.getPrescriptionNo());
        }
        List<PrescriptionVO> result = new ArrayList<>();
        for (String no : noSet) {
            List<Prescription> rows = new ArrayList<>();
            for (Prescription p : list) {
                if (no.equals(p.getPrescriptionNo())) {
                    rows.add(p);
                }
            }
            result.add(buildVo(rows));
        }
        return result;
    }

    /**
     * 按患者查询本人处方列表（RX-04）。
     */
    @Override
    public List<PrescriptionVO> listByPatient(Long patientId) {
        if (patientId == null) {
            return Collections.emptyList();
        }
        List<Prescription> list = prescriptionMapper.selectList(
                new LambdaQueryWrapper<Prescription>()
                        .eq(Prescription::getPatientId, patientId)
                        .orderByDesc(Prescription::getCreatedAt));
        // 按 prescription_no 分组返回
        Set<String> noSet = new LinkedHashSet<>();
        for (Prescription p : list) {
            noSet.add(p.getPrescriptionNo());
        }
        List<PrescriptionVO> result = new ArrayList<>();
        for (String no : noSet) {
            List<Prescription> rows = new ArrayList<>();
            for (Prescription p : list) {
                if (no.equals(p.getPrescriptionNo())) {
                    rows.add(p);
                }
            }
            result.add(buildVo(rows));
        }
        return result;
    }
}