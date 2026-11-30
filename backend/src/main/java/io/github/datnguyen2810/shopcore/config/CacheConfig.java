package io.github.datnguyen2810.shopcore.config;

import io.github.datnguyen2810.shopcore.product.dto.ProductResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.LoggingCacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

@Configuration
// Cho phép xóa cache sau khi transaction do service mở đã commit.
@EnableCaching(order = Ordered.LOWEST_PRECEDENCE - 1)
public class CacheConfig implements CachingConfigurer {

    public static final String PRODUCT_DETAIL = "product-detail";

    @Bean
    public RedisCacheManager cacheManager(
            RedisConnectionFactory connectionFactory,
            @Value("${app.cache.product-detail-ttl:5m}") Duration productDetailTtl
    ) {
        if (productDetailTtl.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException("Product detail cache TTL must be at least 1 ms");
        }

        RedisCacheConfiguration defaults = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(30))
                .disableCachingNullValues()
                .prefixCacheNameWith("shopcore:v1:")
                .serializeKeysWith(SerializationPair.fromSerializer(new StringRedisSerializer()));

        RedisCacheConfiguration productDetail = defaults.entryTtl(productDetailTtl)
                .serializeValuesWith(SerializationPair.fromSerializer(
                        new JacksonJsonRedisSerializer<>(ProductResponse.class)));

        RedisCacheWriter writer = RedisCacheWriter.nonLockingRedisCacheWriter(
                connectionFactory, BatchStrategies.scan(100));

        return RedisCacheManager.builder(writer)
                .cacheDefaults(defaults)
                .withCacheConfiguration(PRODUCT_DETAIL, productDetail)
                // Nếu đang trong transaction, chỉ ghi hoặc xóa cache sau khi commit.
                // Khi rollback, bỏ thao tác đã hoãn. Ngoài transaction, thực hiện ngay.
                .transactionAware()
                .disableCreateOnMissingCache()
                .build();
    }

    @Bean
    @Override
    public CacheErrorHandler errorHandler() {
        return new LoggingCacheErrorHandler(CacheConfig.class.getName(), false);
    }
}
