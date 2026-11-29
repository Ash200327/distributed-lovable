package com.codingshuttle.distributed_lovable.workspace_service.service.impl;

import com.codingshuttle.distributed_lovable.workspace_service.dto.project.DeployResponse;
import com.codingshuttle.distributed_lovable.workspace_service.service.DeploymentService;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecListener;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Service
@RequiredArgsConstructor
@Slf4j
public class KubernetesDeploymentServiceImpl implements DeploymentService {

    private final KubernetesClient client;
    private final StringRedisTemplate redisTemplate;

    @Value("${app.preview.namespace:lovable-previews}")
    private String namespace;

    @Value("${app.preview.domain:previews.lovable.local}")
    private String baseDomain;

    @Value("${app.preview.proxy-port:80}")
    private String proxyPort;

    @Value("${app.preview.ttl-minutes:60}")
    private long previewTtlMinutes;

    @Value("${app.preview.max-busy-pods:10}")
    private int maxBusyPods;

    private final ReentrantLock claimLock = new ReentrantLock();

    private static final String POOL_LABEL = "status";
    private static final String PROJECT_LABEL = "project-id";
    private static final String IDLE = "idle";
    private static final String BUSY = "busy";

    public DeployResponse deploy(Long projectId) {
        // Dynamically build the domain: project-123.app.domain.com
        String domain = "project-" + projectId + "." + baseDomain;

        // Use default port 80 format logic for clean URLs, or explicit ports for local testing
        String formattedUrl = proxyPort.equals("80")
                ? "http://" + domain
                : "http://" + domain + ":" + proxyPort;

        Pod existingPod = findActivePod(projectId);

        if (existingPod != null) {
            log.info("Found existing pod {} for project {}. Resuming...", existingPod.getMetadata().getName(), projectId);
            registerRoute(domain, existingPod);
            return new DeployResponse(formattedUrl);
        }

        return claimAndStartNewPod(projectId, domain, formattedUrl);
    }

    @Override
    public void cleanupDeployment(Long projectId) {
        String domain = "project-" + projectId + "." + baseDomain;
        try {
            redisTemplate.delete("route:" + domain);
            Pod activePod = findActivePod(projectId);
            if (activePod != null) {
                String podName = activePod.getMetadata().getName();
                client.pods().inNamespace(namespace).withName(podName).delete();
                log.info("Cleaned up preview pod {} and route {} for project {}", podName, domain, projectId);
            }
        } catch (Exception e) {
            log.warn("Non-fatal error cleaning up preview deployment for project {}: {}", projectId, e.getMessage());
        }
    }

    private Pod findActivePod(Long projectId) {
        return client.pods().inNamespace(namespace)
                .withLabel(PROJECT_LABEL, projectId.toString())
                .withLabel(POOL_LABEL, BUSY)
                .list().getItems().stream()
                .filter(pod -> pod.getStatus().getPhase().equals("Running"))
                .findFirst()
                .orElse(null);
    }

    private DeployResponse claimAndStartNewPod(Long projectId, String domain, String formattedUrl) {
        Pod pod;
        String podName;

        claimLock.lock();
        try {
            // Double-check inside lock so concurrent clicks on the same project reuse one pod
            Pod existingPod = findActivePod(projectId);
            if (existingPod != null) {
                log.info("Found existing pod {} for project {} inside lock. Resuming...", existingPod.getMetadata().getName(), projectId);
                registerRoute(domain, existingPod);
                return new DeployResponse(formattedUrl);
            }

            evictOldestIfAtCapacity();

            pod = waitForIdlePod();
            podName = pod.getMetadata().getName();
            log.info("Claiming pod {} for project {}", podName, projectId);

            client.pods().inNamespace(namespace).withName(podName).edit(p -> {
                p.getMetadata().getLabels().put(POOL_LABEL, BUSY);
                p.getMetadata().getLabels().put(PROJECT_LABEL, projectId.toString());
                return p;
            });
        } finally {
            claimLock.unlock();
        }

        try {
            String initialSyncCmd = String.format("rm -rf /app/* && mc mirror --overwrite myminio/projects/%d/ /app/", projectId);
            execCommand(podName, "syncer", "sh", "-c", initialSyncCmd);

            String watchCmd = String.format("nohup mc mirror --overwrite --watch myminio/projects/%d/ /app/ > /app/sync.log 2>&1 &", projectId);
            execCommand(podName, "syncer", "sh", "-c", watchCmd);

            String startCmd = "nohup sh -c 'if [ -f /opt/starter/.ready ] && [ -d /opt/starter/node_modules ] && cmp -s /opt/starter/package.json /app/package.json; then cp -a /opt/starter/node_modules /app/node_modules; else npm install --no-audit --no-fund; fi && exec npm run dev -- --host 0.0.0.0 --port 5173' > /app/dev.log 2>&1 &";
            execCommand(podName, "runner", "sh", "-c", startCmd);

            Pod updatedPod = client.pods().inNamespace(namespace).withName(podName).get();
            registerRoute(domain, updatedPod);

            log.info("Deployment successful: {}", formattedUrl);
            return new DeployResponse(formattedUrl);

        } catch (Exception e) {
            log.error("Deployment failed for project {}. Releasing pod {}.", projectId, podName, e);
            client.pods().inNamespace(namespace).withName(podName).delete();
            throw new RuntimeException("Failed to deploy project " + projectId + ": " + e.getMessage(), e);
        }
    }

    private void evictOldestIfAtCapacity() {
        List<Pod> busyPods = client.pods().inNamespace(namespace)
                .withLabel(POOL_LABEL, BUSY)
                .list().getItems();

        if (busyPods.size() < maxBusyPods) {
            return;
        }

        busyPods.stream()
                .min(Comparator.comparing(p -> p.getMetadata().getCreationTimestamp() != null
                        ? p.getMetadata().getCreationTimestamp() : ""))
                .ifPresent(oldest -> {
                    String oldPodName = oldest.getMetadata().getName();
                    String oldProjectId = oldest.getMetadata().getLabels() != null
                            ? oldest.getMetadata().getLabels().get(PROJECT_LABEL) : null;
                    if (oldProjectId != null) {
                        redisTemplate.delete("route:project-" + oldProjectId + "." + baseDomain);
                    }
                    client.pods().inNamespace(namespace).withName(oldPodName).delete();
                    log.info("Evicted oldest busy pod {} (project {}) to enforce maxBusyPods={}", oldPodName, oldProjectId, maxBusyPods);
                });
    }

    private Pod waitForIdlePod() {
        for (int attempt = 0; attempt < 5; attempt++) {
            Pod idle = client.pods().inNamespace(namespace)
                    .withLabel(POOL_LABEL, IDLE)
                    .list().getItems().stream()
                    .filter(p -> p.getStatus() != null && "Running".equals(p.getStatus().getPhase()))
                    .findFirst()
                    .orElse(null);
            if (idle != null) {
                return idle;
            }
            if (attempt < 4) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new RuntimeException("No idle runners available. Please try again in a few seconds.");
    }

    @Scheduled(fixedDelay = 300_000)
    public void cleanupExpiredPreviews() {
        try {
            List<Pod> busyPods = client.pods().inNamespace(namespace)
                    .withLabel(POOL_LABEL, BUSY)
                    .list().getItems();

            for (Pod pod : busyPods) {
                String podName = pod.getMetadata().getName();
                String projectId = pod.getMetadata().getLabels() != null
                        ? pod.getMetadata().getLabels().get(PROJECT_LABEL) : null;
                String routeKey = projectId != null ? "route:project-" + projectId + "." + baseDomain : null;

                if (routeKey == null || !Boolean.TRUE.equals(redisTemplate.hasKey(routeKey))) {
                    client.pods().inNamespace(namespace).withName(podName).delete();
                    log.info("Reaped expired preview pod {} (project {})", podName, projectId);
                }
            }
        } catch (Exception e) {
            log.warn("Preview reaper sweep encountered an error: {}", e.getMessage());
        }
    }

    private void registerRoute(String domain, Pod pod) {
        String podIp = pod.getStatus().getPodIP();
        if (podIp == null) throw new RuntimeException("Pod is running but has no IP!");

        redisTemplate.opsForValue().set("route:" + domain, podIp + ":5173", previewTtlMinutes, TimeUnit.MINUTES);
        log.info("Route Registered: {} -> {} (TTL {}m)", domain, podIp, previewTtlMinutes);
    }

    private void execCommand(String podName, String container, String... command) {
        log.debug("Exec in {}:{} -> {}", podName, container, String.join(" ", command));

        CompletableFuture<String> data = new CompletableFuture<>();
        try (ExecWatch ignored = client.pods().inNamespace(namespace).withName(podName)
                .inContainer(container)
                .writingOutput(new ByteArrayOutputStream())
                .writingError(new ByteArrayOutputStream())
                .usingListener(new ExecListener() {
                    @Override
                    public void onClose(int code, String reason) {
                        data.complete("Done");
                    }
                })
                .exec(command)) {

            if (command[command.length - 1].trim().endsWith("&")) {
                Thread.sleep(500);
            } else {
                data.get(30, TimeUnit.SECONDS);
            }

        } catch (Exception e) {
            log.error("Exec failed", e);
            throw new RuntimeException("Pod Execution Failed", e);
        }
    }


}
