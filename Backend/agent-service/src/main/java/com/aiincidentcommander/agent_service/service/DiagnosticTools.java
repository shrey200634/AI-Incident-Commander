package com.aiincidentcommander.agent_service.service;

import com.aiincidentcommander.agent_service.client.MetricsClient;
import com.aiincidentcommander.agent_service.dto.MetricSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class DiagnosticTools {

    private static final int TIMEOUT_SECONDS = 5;

    private final MetricsClient metricsClient;
    private final RedisConnectionFactory redisConnectionFactory;
    private final String kafkaBootstrapServers;

    public DiagnosticTools(MetricsClient metricsClient,
                           RedisConnectionFactory redisConnectionFactory,
                           @Value("${spring.kafka.bootstrap-servers}") String kafkaBootstrapServers) {
        this.metricsClient = metricsClient;
        this.redisConnectionFactory = redisConnectionFactory;
        this.kafkaBootstrapServers = kafkaBootstrapServers;
    }

    @Tool(description = "Get the live health of a service from Prometheus: whether it is up, " +
            "its error rate (percent of requests failing) and its average latency in milliseconds over the last 5 minutes.")
    public String getServiceHealth(String serviceName) {
        log.info("[TOOL] getServiceHealth({})", serviceName);
        String service = clean(serviceName);
        try {
            Double up = metricsClient.querySingleValue("max(up{job=\"" + service + "\"})");
            if (up == null) {
                return "UNKNOWN: Prometheus has no data for service '" + service + "'. It is not being monitored.";
            }
            MetricSnapshot m = metricsClient.fetchMetrics(service);
            return String.format("up=%s, errorRatePercent=%.1f, avgLatencyMs=%.0f, dataIsStale=%s",
                    up >= 1 ? "yes" : "no", m.getErrorRate(), m.getAvgLatencyMs(), m.isStale());
        } catch (Exception e) {
            return unknown("could not read Prometheus", e);
        }
    }

    @Tool(description = "Get how long ago a service last started. A start shortly before the incident " +
            "suggests a recent restart or deployment may be related.")
    public String getServiceUptime(String serviceName) {
        log.info("[TOOL] getServiceUptime({})", serviceName);
        String service = clean(serviceName);
        try {
            Double seconds = metricsClient.querySingleValue(
                    "time() - max(process_start_time_seconds{job=\"" + service + "\"})");
            if (seconds == null) {
                return "UNKNOWN: Prometheus has no start time for service '" + service + "'.";
            }
            long minutes = Math.round(seconds / 60.0);
            return "Service '" + service + "' last started " + minutes + " minute(s) ago.";
        } catch (Exception e) {
            return unknown("could not read Prometheus", e);
        }
    }

    @Tool(description = "Get the current Kafka consumer lag (messages waiting to be processed) " +
            "for a consumer group id, for example agent-service-group.")
    public String getKafkaConsumerLag(String consumerGroupId) {
        log.info("[TOOL] getKafkaConsumerLag({})", consumerGroupId);
        try (AdminClient admin = newAdminClient()) {
            Map<TopicPartition, OffsetAndMetadata> committed = admin
                    .listConsumerGroupOffsets(consumerGroupId)
                    .partitionsToOffsetAndMetadata()
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (committed == null || committed.isEmpty()) {
                return "UNKNOWN: no committed offsets found for consumer group '" + consumerGroupId + "'.";
            }

            Map<TopicPartition, OffsetSpec> request = new HashMap<>();
            committed.keySet().forEach(tp -> request.put(tp, OffsetSpec.latest()));
            var endOffsets = admin.listOffsets(request).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            long lag = 0;
            for (var entry : committed.entrySet()) {
                if (entry.getValue() == null) continue;
                long end = endOffsets.get(entry.getKey()).offset();
                lag += Math.max(0, end - entry.getValue().offset());
            }
            return "Consumer group '" + consumerGroupId + "' lag: " + lag
                    + " message(s) across " + committed.size() + " partition(s).";
        } catch (Exception e) {
            return unknown("could not read Kafka", e);
        }
    }

    @Tool(description = "Get how many messages are sitting in the dead-letter queue (DLQ) of a service. " +
            "The DLQ topic is named <serviceName>.dlq.")
    public String getDeadLetterQueueDepth(String serviceName) {
        log.info("[TOOL] getDeadLetterQueueDepth({})", serviceName);
        String topic = clean(serviceName) + ".dlq";
        try (AdminClient admin = newAdminClient()) {
            boolean exists = admin.listTopics().names()
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).contains(topic);
            if (!exists) {
                return "DLQ topic '" + topic + "' does not exist, so it holds 0 messages.";
            }

            var description = admin.describeTopics(List.of(topic)).allTopicNames()
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get(topic);
            Map<TopicPartition, OffsetSpec> earliest = new HashMap<>();
            Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
            description.partitions().forEach(p -> {
                TopicPartition tp = new TopicPartition(topic, p.partition());
                earliest.put(tp, OffsetSpec.earliest());
                latest.put(tp, OffsetSpec.latest());
            });
            var start = admin.listOffsets(earliest).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            var end = admin.listOffsets(latest).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            long depth = 0;
            for (TopicPartition tp : latest.keySet()) {
                depth += Math.max(0, end.get(tp).offset() - start.get(tp).offset());
            }
            return "DLQ topic '" + topic + "' holds " + depth + " message(s).";
        } catch (Exception e) {
            return unknown("could not read Kafka", e);
        }
    }

    @Tool(description = "Get Redis memory usage and eviction statistics.")
    public String getRedisMemoryStats() {
        log.info("[TOOL] getRedisMemoryStats()");
        RedisConnection connection = null;
        try {
            connection = redisConnectionFactory.getConnection();
            Properties memory = connection.serverCommands().info("memory");
            Properties stats = connection.serverCommands().info("stats");
            return String.format("usedMemory=%s, maxMemory=%s, evictedKeys=%s",
                    memory.getProperty("used_memory_human", "?"),
                    memory.getProperty("maxmemory_human", "?"),
                    stats.getProperty("evicted_keys", "?"));
        } catch (Exception e) {
            return unknown("could not read Redis", e);
        } finally {
            if (connection != null) {
                connection.close();
            }
        }
    }

    private AdminClient newAdminClient() {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrapServers);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, TIMEOUT_SECONDS * 1000);
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, TIMEOUT_SECONDS * 1000);
        return AdminClient.create(props);
    }

    /** Keeps only characters that are valid in a service name, so the AI cannot inject query syntax. */
    private String clean(String name) {
        return name == null ? "" : name.trim().replaceAll("[^A-Za-z0-9_.-]", "");
    }

    private String unknown(String what, Exception e) {
        log.warn("[TOOL] {}: {}", what, e.getMessage());
        return "UNKNOWN: " + what + " (" + e.getClass().getSimpleName() + ").";
    }
}