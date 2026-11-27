package com.codingshuttle.distributed_lovable.workspace_service.config;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "minio")
@Data
@Slf4j
public class StorageConfig {

    private String url;
    private String accessKey;
    private String secretKey;
    private String projectBucket = "projects";

    @Bean
    public MinioClient minioClient() {
        return MinioClient.builder()
                .endpoint(url)
                .credentials(accessKey, secretKey)
                .build();
    }

    @Bean
    public ApplicationRunner initMinioBucket(MinioClient minioClient) {
        return args -> {
            try {
                String bucket = (projectBucket != null && !projectBucket.isBlank()) ? projectBucket : "projects";
                boolean found = minioClient.bucketExists(
                        BucketExistsArgs.builder().bucket(bucket).build()
                );
                if (!found) {
                    minioClient.makeBucket(
                            MakeBucketArgs.builder().bucket(bucket).build()
                    );
                    log.info("Auto-created MinIO bucket: {}", bucket);
                } else {
                    log.info("MinIO bucket '{}' already exists.", bucket);
                }
            } catch (Exception e) {
                log.warn("MinIO bucket initialization notice (will ensure on upload): {}", e.getMessage());
            }
        };
    }
}
