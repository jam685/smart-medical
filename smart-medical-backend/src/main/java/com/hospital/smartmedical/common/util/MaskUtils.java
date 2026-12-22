package com.hospital.smartmedical.common.util;

import java.util.regex.Pattern;

/**
 * 日志脱敏工具类。
 *
 * <p>用途：日志文件中禁止出现明文手机号、身份证号、邮箱，以及过长的用户输入（病历/对话内容）。
 * 所有业务代码里打敏感信息日志时，必须先用这个工具处理。</p>
 *
 * <p>设计原则：所有方法都做 null / 空串兜底，调用方不用额外判空。</p>
 */
public final class MaskUtils {

    /** 18 位身份证号（末位可为 X）。必须优先于手机号处理，否则会被 11 位手机号规则从中间切断 */
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("\\b\\d{17}[\\dXx]\\b");

    /** 中国大陆手机号 */
    private static final Pattern PHONE_PATTERN = Pattern.compile("\\b1[3-9]\\d{9}\\b");

    /** 邮箱地址 */
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    private MaskUtils() {
        // 禁止实例化
    }

    /**
     * 手机号脱敏：11 位号码中间 4 位替换成 ****。
     * 长度不足 11 位或含非数字字符，原样返回（不做猜测性处理）。
     *
     * @param phone 手机号
     * @return 脱敏后的字符串，null 输入返回 ""
     */
    public static String phone(String phone) {
        if (phone == null || phone.isBlank()) return "";
        if (phone.length() != 11) return phone;
        if (!phone.matches("\\d{11}")) return phone;
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }

    /**
     * 身份证号脱敏：18 位号码保留前 3 位与后 4 位，中间 **** 填充。
     * 15 位同理。长度不足原样返回。
     *
     * @param idCard 身份证号
     * @return 脱敏后的字符串，null 输入返回 ""
     */
    public static String idCard(String idCard) {
        if (idCard == null || idCard.isBlank()) return "";
        int len = idCard.length();
        if (len == 18) {
            return idCard.substring(0, 3) + "***********" + idCard.substring(14);
        }
        if (len == 15) {
            return idCard.substring(0, 3) + "********" + idCard.substring(11);
        }
        return idCard;
    }

    /**
     * 邮箱脱敏：保留 @ 前第一位和 @ 后面的完整域名，中间 **** 填充。
     *
     * @param email 邮箱
     * @return 脱敏后的字符串，null 输入返回 ""
     */
    public static String email(String email) {
        if (email == null || email.isBlank()) return "";
        int at = email.indexOf('@');
        if (at <= 1) return email;
        return email.charAt(0) + "****" + email.substring(at);
    }

    /**
     * 通用文本截断：日志里打用户输入/对话内容时，只保留前 maxLen 个字符，防止一大段病历/对话内容进日志文件。
     *
     * @param text   原始文本
     * @param maxLen 最大保留长度（建议 50~100）
     * @return 截断后的字符串，超过 maxLen 时追加 "..." 标记，null 输入返回 ""
     */
    public static String truncate(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        if (maxLen <= 0) return text;
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen) + "...";
    }

    /**
     * 姓名脱敏：保留姓（第一个字符）和最后一个字符，中间用 * 填充。
     * 单字姓名原样返回。
     *
     * @param name 姓名
     * @return 脱敏后的字符串
     */
    public static String name(String name) {
        if (name == null || name.isBlank()) return "";
        int len = name.length();
        if (len <= 1) return name;
        if (len == 2) return name.charAt(0) + "*";
        StringBuilder sb = new StringBuilder();
        sb.append(name.charAt(0));
        sb.append("*".repeat(Math.max(0, len - 2)));
        sb.append(name.charAt(len - 1));
        return sb.toString();
    }

    /**
     * 自由文本脱敏 + 截断：对文本中的身份证号、手机号、邮箱就地打码，再按 maxLen 截断。
     *
     * <p>用于日志打印用户输入 / 对话内容等无法按固定字段脱敏的场景。
     * 注意：正则只能覆盖结构化敏感信息，病情描述等自然语言正文本身仍属敏感，
     * 生产环境应仅在 debug 级别输出本方法的返回值。</p>
     *
     * @param text   原始文本
     * @param maxLen 脱敏后最大保留长度
     * @return 脱敏并截断的文本，null 输入返回 ""
     */
    public static String sensitiveText(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        // 顺序敏感：先 18 位身份证，再 11 位手机号，最后邮箱（避免身份证被手机号规则切分误伤）
        String masked = ID_CARD_PATTERN.matcher(text).replaceAll(m -> idCard(m.group()));
        masked = PHONE_PATTERN.matcher(masked).replaceAll(m -> phone(m.group()));
        masked = EMAIL_PATTERN.matcher(masked).replaceAll(m -> email(m.group()));
        return truncate(masked, maxLen);
    }
}
