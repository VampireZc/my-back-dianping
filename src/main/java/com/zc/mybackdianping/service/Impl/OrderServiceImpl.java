package com.zc.mybackdianping.service.Impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zc.mybackdianping.constants.RedisConstants;
import com.zc.mybackdianping.constants.SystemConstants;
import com.zc.mybackdianping.service.ISeckillVoucherService;
import com.zc.mybackdianping.vo.OrderVO;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.dto.UserDTO;
import com.zc.mybackdianping.entity.VoucherOrder;
import com.zc.mybackdianping.mapper.OrderMapper;
import com.zc.mybackdianping.service.IOrderService;
import com.zc.mybackdianping.service.IVoucherOrderService;
import com.zc.mybackdianping.utils.UserContent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.framework.AopContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderServiceImpl implements IOrderService {
    private final OrderMapper orderMapper;
    private final IVoucherOrderService voucherOrderService;
    private final StringRedisTemplate stringRedisTemplate;
    private final ISeckillVoucherService seckillVoucherService;


    @Override
    public Result queryPage(Integer status, int current) {
        UserDTO user = UserContent.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long userId = user.getId();
        // 设置版本号
        String verKey = RedisConstants.ORDER_PAGE_VER_KEY + userId;
        // 设置版本号初始值为0
        Long increment = stringRedisTemplate.opsForValue().increment(verKey, 0);
        String listKey = RedisConstants.ORDER_PAGE_KEY + userId + ":" + increment + ":" + status;

        List<OrderVO> orderVOList = Collections.emptyList();
        String string = stringRedisTemplate.opsForValue().get(listKey);
        if (string != null){
            log.info("从缓存中获取订单列表");
            orderVOList = JSONUtil.toList(string, OrderVO.class);
        }else { // 查数据库构建缓存
            // 随机时间延迟
            long expireTime =(RedisConstants.ORDER_PAGE_EXPIRE_KEY + ((long) (Math.random() * 10) + 5));
            log.info("重建列表缓存：{}, 过期时间：{} ", status, expireTime);
            orderVOList = orderMapper.queryByUserID(userId, status);
            stringRedisTemplate.opsForValue().set(
                    listKey,
                    JSONUtil.toJsonStr(orderVOList),
                    expireTime,
                    TimeUnit.MINUTES
            );
        }

        // 处理分页信息
        Page<OrderVO> page = new Page<>(current, SystemConstants.DEFAULT_PAGE_SIZE);
        page.setTotal(orderVOList.size());
        int from =  Math.min((current - 1) * SystemConstants.DEFAULT_PAGE_SIZE, orderVOList.size());
        int to = Math.min(from + SystemConstants.DEFAULT_PAGE_SIZE, orderVOList.size());
        page.setRecords(orderVOList.subList(from,to));
        return Result.ok(page);
    }

    @Override
    public Result getOrder(Long id) {
        UserDTO user = UserContent.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long userId = user.getId();
        OrderVO orderVO = orderMapper.queryByOrderID(userId,  id);
        if (orderVO == null){
            return Result.fail("订单不存在");
        }
        return Result.ok(orderVO);
    }

    @Override
    public Result payOrder(Long id) {
        UserDTO user = UserContent.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long userId = user.getId();

        if (isValidOrder(id, userId, "1")){
            return Result.fail("订单不存在");
        }

        boolean update = voucherOrderService.update()
                .set("status", 2)
                .set("pay_time", LocalDateTime.now())
                .set("pay_type", 1)
                .eq("id", id)
                .eq("user_id", userId)
                .eq("status", 1)
                .update();

        if (!update){
            return Result.fail("支付失败");
        }

        log.info("订单支付成功");
        updateVersion(userId); // 修改版本号
        return Result.ok("支付成功");
    }

    @Override
    public Result useOrder(Long id) {
        UserDTO user = UserContent.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long userId = user.getId();

        if (isValidOrder(id, userId, "2")){
            return Result.fail("订单不存在");
        }

        boolean update = voucherOrderService.update()
                .set("use_time", LocalDateTime.now())
                .set("status", 3)
                .eq("id", id)
                .eq("user_id", userId)
                .eq("status", 2)
                .update();

        if (!update){
            return Result.fail("核销失败");
        }
        log.info("订单核销成功");
        updateVersion(userId); // 修改版本号
        return Result.ok("核销成功");
    }

    @Override
    public Result cancelOrder(Long id) {
        try {
            IOrderService proxy = (IOrderService) AopContext.currentProxy();
            return proxy.cancelOrder(id, false);
        } catch (Exception e) {
            log.error("订单取消失败，orderId={}", id, e);
            return Result.fail("订单取消失败");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result cancelOrder(Long id,boolean byMq) {
        Long userId;
        VoucherOrder order = voucherOrderService.getById(id);
        if (byMq) { // 通过消息队列
            if (order == null || !Integer.valueOf(1).equals(order.getStatus())) {
                // 订单不存在或已支付/已核销/已取消：属于业务终态，幂等跳过，不再恢复库存
                return Result.ok("订单已是终态，无需取消");
            }
            userId = order.getUserId();
        } else { // 通过用户请求
            UserDTO user = UserContent.getUser();
            if (user == null) {
                return Result.fail("用户未登录");
            }
            if (order == null) {
                return Result.fail("订单不存在");
            }
            userId = user.getId();
        }


        boolean update = voucherOrderService.update()
                .set("refund_time", LocalDateTime.now())
                .set("status", 4)
                .eq("id", id)
                .eq("user_id", userId)
                .eq("status", 1)
                .update();

        if (!update){
            if (byMq) { // 并发下已被其他线程取消或支付，幂等成功，避免重复恢复库存
                return Result.ok("订单状态已变更，无需取消");
            }
            return Result.fail("取消失败");
        }
        log.info("订单取消成功");
        Long voucherId = order.getVoucherId();
        // 仅秒杀券才在 tb_seckill_voucher 表中有库存记录；普通券跳过秒杀库存回补，避免更新0行误触发回滚
        boolean isSeckill = seckillVoucherService.getById(voucherId) != null;
        if (isSeckill) {
            boolean stockUpdated = seckillVoucherService.update()
                    .setSql("stock = stock + 1")
                    .eq("voucher_id", voucherId)
                    .update();

            if (!stockUpdated) {
                throw new IllegalStateException("恢复秒杀库存失败，voucherId=" + voucherId);
            }
        }
        // 回滚操作
        Runnable redisRollback = () -> rollbackRedisAfterCancel(id, voucherId, userId, isSeckill);
        if (TransactionSynchronizationManager.isSynchronizationActive()){ // 如果当前存在事务
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() { // 事务提交后执行
                            redisRollback.run();
                        }
                    }
            );
        }else {
            redisRollback.run();
        }
        return Result.ok("取消成功");
    }


    // 判断订单是否有效
    public boolean isValidOrder(Long id, Long userId, String status){
        VoucherOrder order = voucherOrderService.getOne(
                new QueryWrapper<VoucherOrder>()
                        .eq("id", id)
                        .eq("user_id", userId)
                        .eq("status", status)
        );

        return BeanUtil.isEmpty(order);
    }

    // 修改版本号
    public void updateVersion(Long userId){
        log.info("修改版本号：userId={}", userId);
        String verKey = RedisConstants.ORDER_PAGE_VER_KEY + userId;
        // 增加版本号
        stringRedisTemplate.opsForValue().increment(verKey);
    }

    // 取消订单成功再操作redis（供秒杀发送失败直接复用）
    public void rollbackRedisAfterCancel(Long orderId, Long voucherId, Long userId){
        rollbackRedisAfterCancel(orderId, voucherId, userId, true);
    }

    public void rollbackRedisAfterCancel(Long orderId, Long voucherId, Long userId, boolean isSeckill){
        try{
            if (isSeckill) {
                log.info("开始回滚Redis：orderId={}, voucherId={}, userId={}", orderId, voucherId, userId);
                // 删除优惠券的领取记录
                Long remove = stringRedisTemplate.opsForSet().remove(RedisConstants.SECKILL_ORDER_KEY + voucherId, userId.toString());
                if (remove != null && remove > 0){
                    String key = RedisConstants.SECKILL_STOCK_KEY + voucherId;
                    if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))){
                        // 恢复缓存库存
                        stringRedisTemplate.opsForValue().increment(key);
                        log.info("回滚Redis成功：orderId={}, voucherId={}, userId={}", orderId, voucherId, userId);
                    }
                }
            }
            updateVersion(userId); // 修改版本号
        }catch (Exception e){
            log.error("回滚订单Redis失败：orderId={}, voucherId={}, userId={}", orderId, voucherId, userId, e);
        }

    }

}
