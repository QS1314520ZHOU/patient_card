package com.patientcard.patient_card_backend.config;

import com.mongodb.AuthenticationMechanism;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

import javax.annotation.PostConstruct;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

@Configuration
public class SmartCareMongoConfig {

    /** 本系统自有（可写）集合：不得与源集合重名，否则会写坏源数据。 */
    private static final String[] OWN_COLLECTIONS = {
            "patientCardOpoMarks", "patientCardGroupMappings"};
    /** 已知源集合（只读）：配置改名也不得让自有集合与之重名。 */
    private static final String[] KNOWN_SOURCE_COLLECTIONS = {
            "patient", "score", "bedside", "deviceBind", "configBed", "department"};

    @Value("${mongo.collections.patient:patient}") private String patientCollection;
    @Value("${mongo.collections.score:score}") private String scoreCollection;
    @Value("${mongo.collections.deviceBind:deviceBind}") private String deviceBindCollection;
    @Value("${mongo.collections.bedside:bedside}") private String bedsideCollection;
    @Value("${mongo.collections.handoverDraft:handoverDraft}") private String handoverDraftCollection;

    @PostConstruct
    void validateOwnCollections() {
        validateCollectionNames(handoverDraftCollection,
                Arrays.asList(patientCollection, scoreCollection, deviceBindCollection, bedsideCollection));
    }

    static void validateCollectionNames(String handoverDraft, Collection<String> configuredSources) {
        Set<String> sources = new HashSet<>();
        for (String s : KNOWN_SOURCE_COLLECTIONS) sources.add(s.toLowerCase(Locale.ROOT));
        if (configuredSources != null) {
            for (String s : configuredSources) {
                if (s != null && !s.trim().isEmpty()) sources.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (handoverDraft == null || handoverDraft.trim().isEmpty()) {
            throw new IllegalStateException("mongo.collections.handoverDraft 未配置，拒绝启动");
        }
        java.util.List<String> own = new java.util.ArrayList<>(Arrays.asList(OWN_COLLECTIONS));
        own.add(handoverDraft.trim());
        for (String name : own) {
            if (sources.contains(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException(
                        "自有集合 " + name + " 与源集合重名，拒绝启动（请修改 mongo.collections 配置）");
            }
        }
        for (String source : sources) {
            if (source.startsWith("order_alert_config_")) {
                throw new IllegalStateException(
                        "源集合 " + source + " 与自有医嘱预警配置集合前缀冲突，拒绝启动");
            }
        }
    }

    @Bean(destroyMethod = "close")
    @Primary
    public MongoClient mongoClient(
            @Value("${mongo.host}") String host,
            @Value("${mongo.port}") int port,
            @Value("${mongo.username:}") String username,
            @Value("${mongo.password:}") String password,
            @Value("${mongo.authSource:${mongo.database}}") String authSource,
            @Value("${mongo.authMechanism:SCRAM-SHA-256}") String authMechanism) {
        MongoClientSettings.Builder builder = MongoClientSettings.builder()
                .applyToClusterSettings(settings -> settings.hosts(
                        Collections.singletonList(new ServerAddress(host, port))));
        if (username != null && !username.trim().isEmpty()) {
            MongoCredential credential = MongoCredential
                    .createCredential(username.trim(), authSource, password.toCharArray())
                    .withMechanism(AuthenticationMechanism.fromMechanismName(authMechanism));
            builder.credential(credential);
        }
        return MongoClients.create(builder.build());
    }

    @Bean
    @Primary
    public MongoDatabaseFactory mongoDatabaseFactory(
            MongoClient mongoClient,
            @Value("${mongo.database}") String database) {
        return new SimpleMongoClientDatabaseFactory(mongoClient, database);
    }

    @Bean
    @Primary
    public MongoTemplate mongoTemplate(MongoDatabaseFactory mongoDatabaseFactory) {
        return new MongoTemplate(mongoDatabaseFactory);
    }

    /**
     * DataCenter（VI_ICU_ZYYZ 隔离/抢救医嘱）第二库。
     * mongo.center.database 留空则不创建，隔离与夜间抢救功能降级为不可用。
     * host/port/凭证缺省跟随主库配置。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(value = "mongo.center.database")
    public MongoClient centerMongoClient(
            @Value("${mongo.center.host:${mongo.host}}") String host,
            @Value("${mongo.center.port:${mongo.port}}") int port,
            // 凭证同样缺省跟随主库；仅显式置空（mongo.center.username: ""）才退化为免认证连接
            @Value("${mongo.center.username:${mongo.username}}") String username,
            @Value("${mongo.center.password:${mongo.password}}") String password,
            @Value("${mongo.center.authSource:${mongo.center.database}}") String authSource,
            @Value("${mongo.center.authMechanism:SCRAM-SHA-1}") String authMechanism) {
        boolean auth = username != null && !username.trim().isEmpty();
        LoggerFactory.getLogger(SmartCareMongoConfig.class).info(
                "DataCenter Mongo: port={}, authSource={}, authMechanism={}, auth={}",
                port, authSource, authMechanism, auth);
        MongoClientSettings.Builder builder = MongoClientSettings.builder()
                .applyToClusterSettings(settings -> settings.hosts(
                        Collections.singletonList(new ServerAddress(host, port))));
        if (auth) {
            MongoCredential credential = MongoCredential
                    .createCredential(username.trim(), authSource, password.toCharArray());
            if (authMechanism != null && !authMechanism.trim().isEmpty()) {
                credential = credential.withMechanism(AuthenticationMechanism.fromMechanismName(authMechanism.trim()));
            }
            builder.credential(credential);
        }
        return MongoClients.create(builder.build());
    }

    @Bean
    @ConditionalOnProperty(value = "mongo.center.database")
    public MongoTemplate centerMongoTemplate(
            @Qualifier("centerMongoClient") MongoClient centerMongoClient,
            @Value("${mongo.center.database}") String centerDatabase) {
        return new MongoTemplate(
                new SimpleMongoClientDatabaseFactory(centerMongoClient, centerDatabase));
    }
}
