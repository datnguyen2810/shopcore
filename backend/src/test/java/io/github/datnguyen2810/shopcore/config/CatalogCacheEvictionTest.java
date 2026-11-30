package io.github.datnguyen2810.shopcore.config;

import io.github.datnguyen2810.shopcore.category.CategoryMapper;
import io.github.datnguyen2810.shopcore.category.CategoryRepository;
import io.github.datnguyen2810.shopcore.category.CategoryService;
import io.github.datnguyen2810.shopcore.category.CategoryServiceImpl;
import io.github.datnguyen2810.shopcore.inventory.InventoryRepository;
import io.github.datnguyen2810.shopcore.product.ProductMapper;
import io.github.datnguyen2810.shopcore.product.ProductRepository;
import io.github.datnguyen2810.shopcore.product.ProductService;
import io.github.datnguyen2810.shopcore.product.ProductServiceImpl;
import io.github.datnguyen2810.shopcore.product.ProductStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.convert.ConversionService;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringJUnitConfig({CacheConfig.class, CatalogCacheEvictionTest.TransactionConfig.class,
        ProductServiceImpl.class, CategoryServiceImpl.class, ProductMapper.class, CategoryMapper.class})
class CatalogCacheEvictionTest {

    @Autowired private ProductService products;
    @Autowired private CategoryService categories;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private ProductRepository productRepository;
    @MockitoBean private CategoryRepository categoryRepository;
    @MockitoBean private InventoryRepository inventoryRepository;
    @MockitoBean private DataSource dataSource;
    @MockitoBean private RedisConnectionFactory redisConnectionFactory;

    private final Connection database = mock(Connection.class);
    private final RedisConnection redis = mock(RedisConnection.class);
    private final RedisKeyCommands redisKeys = mock(RedisKeyCommands.class);

    @BeforeEach
    void setUp() throws SQLException {
        when(dataSource.getConnection()).thenReturn(database);
        when(redisConnectionFactory.getConnection()).thenReturn(redis);
        when(redis.keyCommands()).thenReturn(redisKeys);
    }

    @Test
    void deleteProduct_whenOuterTransactionCommits_evictsOnlyTheProductKey() throws SQLException {
        UUID id = UUID.randomUUID();
        when(productRepository.softDeleteById(eq(id), eq(ProductStatus.INACTIVE), any())).thenReturn(1);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            products.deleteById(id);
            verifyNoInteractions(redisKeys);
        });

        var order = inOrder(database, redisKeys);
        order.verify(database).commit();
        order.verify(redisKeys).del(("shopcore:v1:product-detail::" + id).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void deleteProduct_whenOuterTransactionRollsBack_preservesTheCache() throws SQLException {
        UUID id = UUID.randomUUID();
        when(productRepository.softDeleteById(eq(id), eq(ProductStatus.INACTIVE), any())).thenReturn(1);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            products.deleteById(id);
            status.setRollbackOnly();
        });

        verify(database).rollback();
        verifyNoInteractions(redisKeys);
    }

    @Test
    void deleteCategory_afterCommit_scansOnlyProductDetailKeys() throws SQLException {
        @SuppressWarnings("unchecked")
        Cursor<byte[]> emptyResults = mock(Cursor.class);
        when(redisKeys.scan(any(ScanOptions.class))).thenReturn(emptyResults);

        categories.deleteCategory(UUID.randomUUID());

        var scanOptions = ArgumentCaptor.forClass(ScanOptions.class);
        var order = inOrder(database, redisKeys);
        order.verify(database).commit();
        order.verify(redisKeys).scan(scanOptions.capture());
        assertThat(scanOptions.getValue().getBytePattern())
                .isEqualTo("shopcore:v1:product-detail::*".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void deleteProduct_whenRedisIsUnavailable_returnsAfterDatabaseCommit() throws SQLException {
        UUID id = UUID.randomUUID();
        when(productRepository.softDeleteById(eq(id), eq(ProductStatus.INACTIVE), any())).thenReturn(1);
        when(redisConnectionFactory.getConnection()).thenThrow(new RedisConnectionFailureException("Redis offline"));

        products.deleteById(id);

        var order = inOrder(database, redisConnectionFactory);
        order.verify(database).commit();
        order.verify(redisConnectionFactory).getConnection();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionConfig {
        @Bean
        static ConversionService conversionService() {
            return ApplicationConversionService.getSharedInstance();
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }
    }
}
