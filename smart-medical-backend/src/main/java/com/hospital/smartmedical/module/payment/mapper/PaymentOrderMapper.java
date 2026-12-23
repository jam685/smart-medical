package com.hospital.smartmedical.module.payment.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hospital.smartmedical.module.payment.entity.PaymentOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 挂号支付单 Mapper。
 *
 * <p>状态流转全部使用带条件的单条 UPDATE，保证支付/超时关闭/取消并发时只有一方成功。</p>
 */
@Mapper
public interface PaymentOrderMapper extends BaseMapper<PaymentOrder> {

    /** 待支付 → 已支付（支付成功）；返回 0 表示支付单已被关闭/已支付 */
    @Update("UPDATE sm_payment_order SET status = 'PAID', pay_method = #{payMethod}, paid_at = #{paidAt}, updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'UNPAID'")
    int markPaidIfUnpaid(@Param("id") Long id, @Param("payMethod") String payMethod,
                         @Param("paidAt") LocalDateTime paidAt);

    /** 待支付 → 已关闭（用户取消或支付超时）；返回 0 表示已被支付/已关闭 */
    @Update("UPDATE sm_payment_order SET status = 'CLOSED', updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'UNPAID'")
    int closeIfUnpaid(@Param("id") Long id);
}
