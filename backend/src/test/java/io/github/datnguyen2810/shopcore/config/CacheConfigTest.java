package io.github.datnguyen2810.shopcore.config;

import io.github.datnguyen2810.shopcore.product.ProductStatus;
import io.github.datnguyen2810.shopcore.product.dto.ProductImageResponse;
import io.github.datnguyen2810.shopcore.product.dto.ProductResponse;
import org.junit.jupiter.api.Test;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

class CacheConfigTest {

    @Test
    void productDetailSerializer_roundTripsProductAndNestedImages() {
        RedisCacheConfiguration config = productDetailConfiguration(createManager(Duration.ofMinutes(5)));
        SerializationPair<Object> serializer = config.getValueSerializationPair();
        ProductResponse product = ProductResponse.builder()
                .id(UUID.randomUUID())
                .sku("PHONE-1")
                .name("Điện thoại")
                .slug("phone-1")
                .price(new BigDecimal("120.50"))
                .status(ProductStatus.ACTIVE)
                .categoryId(UUID.randomUUID())
                .categoryName("Phones")
                .images(List.of(ProductImageResponse.builder()
                        .id(UUID.randomUUID())
                        .url("https://example.com/phone.jpg")
                        .displayOrder(1)
                        .build()))
                .version(3L)
                .createdAt(Instant.parse("2026-11-29T01:00:00.123456Z"))
                .updatedAt(Instant.parse("2026-11-29T02:00:00Z"))
                .build();

        Object cachedProduct = serializer.read(serializer.write(product));

        assertThat(cachedProduct).isInstanceOf(ProductResponse.class);
        assertThat(cachedProduct).usingRecursiveComparison().isEqualTo(product);
    }

    @Test
    void cacheManager_usesConfiguredTtlAndOnlyCreatesNamedCache() {
        Duration ttl = Duration.ofSeconds(45);
        RedisCacheManager manager = createManager(ttl);
        RedisCacheConfiguration config = productDetailConfiguration(manager);

        assertThat(config.getTtlFunction().getTimeToLive(UUID.randomUUID(), null)).isEqualTo(ttl);
        assertThat(config.getKeyPrefixFor("product-detail")).isEqualTo("shopcore:v1:product-detail::");
        assertThat(config.getAllowCacheNullValues()).isFalse();
        assertThat(manager.getCache("unknown")).isNull();
    }

    @Test
    void cacheManager_rejectsTtlBelowRedisMillisecondPrecision() {
        assertThatIllegalArgumentException().isThrownBy(() -> createManager(Duration.ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> createManager(Duration.ofNanos(1)));
    }

    private RedisCacheManager createManager(Duration ttl) {
        RedisCacheManager manager = new CacheConfig().cacheManager(mock(RedisConnectionFactory.class), ttl);
        manager.afterPropertiesSet();
        return manager;
    }

    private RedisCacheConfiguration productDetailConfiguration(RedisCacheManager manager) {
        var cache = (TransactionAwareCacheDecorator) manager.getCache(CacheConfig.PRODUCT_DETAIL);
        return ((RedisCache) cache.getTargetCache()).getCacheConfiguration();
    }
}
