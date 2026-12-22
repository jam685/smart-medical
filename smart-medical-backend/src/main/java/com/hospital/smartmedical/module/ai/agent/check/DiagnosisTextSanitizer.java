package com.hospital.smartmedical.module.ai.agent.check;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 诊断/处置建议草稿清理工具。
 *
 * <p>模型在 diagnosisDraft / adviceDraft 中偶尔会写入面向医生的元提示，例如
 * “最终诊断需杨医生确认。”、“建议医生结合……确认诊断……”。这些文字一旦被医生直接确认，
 * 会进入正式诊断和处方，造成患者侧看到“需医生确认”的草稿话术。本工具在评估结果解析与
 * 医生确认诊断时清理这类元提示，仅去掉医生指令/免责声明句，保留真正的诊断与患者处置建议。</p>
 */
public final class DiagnosisTextSanitizer {

    /** 诊断中的“待医生确认/仅供参考/不构成诊断”等元提示句 */
    private static final Pattern DIAGNOSIS_META = Pattern.compile(
            "(最终诊断|最终结论|诊断结论|以上诊断|上述诊断|本诊断|诊断结果).{0,24}(需|待|请|由|须|供).{0,12}(医生|医师|临床医生).{0,10}(确认|核实|评估|判断)"
                    + "|(需|待|请|由|须|供).{0,12}(医生|医师|临床医生).{0,10}(确认|核实|评估|判断).{0,12}(诊断|结论)?"
                    + "|仅供参考|不构成诊断|以医生确认为准|供医生参考|需医生进一步");

    /** 处置建议中“建议医生结合……确认诊断/请医生核实……”等面向医生的指令句 */
    private static final Pattern ADVICE_META = Pattern.compile(
            "^\\s*(建议|请|需|由|提请|供).{0,12}(医生|医师|临床医生)"
                    + "|^\\s*(建议|请|需|由|提请|供).{0,24}(结合|参考).{0,50}(指南|检查|报告|结果).{0,24}(确认|评估|判断|决定)"
                    + "|(需|待|请|由|须).{0,10}(医生|医师|临床医生).{0,10}(确认|核实|评估)"
                    + "|最终诊断需.{0,16}确认|仅供参考|不构成诊断|以医生确认为准");

    private DiagnosisTextSanitizer() {
    }

    /** 清理诊断草稿/确认诊断中的医生确认类元提示。 */
    public static String cleanDiagnosis(String text) {
        return clean(text, DIAGNOSIS_META);
    }

    /** 清理处置建议中的医生指令类元提示（保留面向患者的建议）。 */
    public static String cleanAdvice(String text) {
        return clean(text, ADVICE_META);
    }

    private static String clean(String text, Pattern metaPattern) {
        if (text == null || text.isBlank()) {
            return text == null ? "" : text.trim();
        }
        // 按中文/英文句末标点与换行拆句，保留原有非元提示句子
        String[] sentences = text.split("(?<=[。；;！!？?\\n])");
        List<String> kept = new ArrayList<>();
        for (String raw : sentences) {
            String s = raw == null ? "" : raw.trim();
            if (s.isEmpty()) {
                continue;
            }
            if (metaPattern.matcher(s).find()) {
                continue;
            }
            kept.add(s);
        }
        return String.join("", kept).trim();
    }
}
