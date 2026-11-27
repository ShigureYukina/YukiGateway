package com.nageoffer.shortlink.aigateway.sync;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 上游元数据同步的定时入口。
 * <p>
 * 间隔与首次延迟直接从配置读取，因此必须写成 ISO-8601（如 {@code PT12H}）——
 * {@code @Scheduled} 只认 ISO-8601 或纯毫秒数，写成 {@code 12h} 会在启动时直接报错。
 * 首次延迟给得比较长，避免应用刚起来就抢网络资源，也让测试不会跑到同步任务。
 * <p>
 * 占位符必须写全前缀（{@code short-link.ai-gateway.*}）：这里曾是 {@code ai-gateway.*}，
 * 与 yml 的键对不上，导致改 yml 的 interval 静默不生效、一直用注解里的默认值。
 * <p>
 * <b>类级开关</b>：此前这个 Bean 无条件注册，两个自动同步都关掉之后定时器仍在
 * PT60S / PT12H 醒来跑空——{@code ModelPriceSyncService} 里判开关后直接返回，
 * 功能上没错，但一个完全不出网的部署不该留一个永远空转的定时器。
 * 现在整个 Bean 在「两个自动同步都关」或「总开关关闭」时不注册：
 * <ul>
 *   <li>{@code sync.scheduled-enabled=false}：总开关，用于完全托管给外部调度或纯离线环境；</li>
 *   <li>{@code sync.price.enabled} 与 {@code sync.model.enabled} 都为 false：没有要跑的活。</li>
 * </ul>
 * 两个子开关仍各自在 service 里判一次——早期返回保证「开关关掉后即使被手工触发也不出网」，
 * 与这里的「定时器不注册」是两层，缺任一层都会留下一条意外出网的路径。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnExpression("${short-link.ai-gateway.sync.scheduled-enabled:true} && "
        + "(${short-link.ai-gateway.sync.price.enabled:true} || "
        + "${short-link.ai-gateway.sync.model.enabled:true})")
public class GatewaySyncScheduler {

    private final ModelPriceSyncService modelPriceSyncService;

    private final ModelCatalogSyncService modelCatalogSyncService;

    @Scheduled(initialDelayString = "${short-link.ai-gateway.sync.price.initial-delay:PT60S}",
            fixedDelayString = "${short-link.ai-gateway.sync.price.interval:PT12H}")
    public void syncModelPrices() {
        modelPriceSyncService.syncNow()
                .subscribe(status -> log.debug("scheduled model price sync: {}", status),
                        ex -> log.warn("scheduled model price sync failed: {}", ex.getMessage()));
    }

    @Scheduled(initialDelayString = "${short-link.ai-gateway.sync.model.initial-delay:PT90S}",
            fixedDelayString = "${short-link.ai-gateway.sync.model.interval:PT6H}")
    public void syncModelCatalog() {
        modelCatalogSyncService.syncNow()
                .subscribe(status -> log.debug("scheduled model catalog sync: {}", status),
                        ex -> log.warn("scheduled model catalog sync failed: {}", ex.getMessage()));
    }
}
