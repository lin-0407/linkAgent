package com.link.linkagent.knowledge.service;

import com.link.linkagent.knowledge.config.KnowledgeHybridStore;
import com.link.linkagent.knowledge.config.KnowledgeRagProperties;
import com.link.linkagent.knowledge.config.KnowledgeVectorStore;
import com.link.linkagent.knowledge.mapper.KnowledgeReferenceVideoMapper;
import com.link.linkagent.knowledge.model.ReferenceVideoRecord;
import com.link.linkagent.knowledge.model.ReferenceVideoSearchRequest;
import com.link.linkagent.knowledge.rag.KnowledgeRerankClient;
import com.link.linkagent.settings.service.RuntimeSettingService;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.MilvusServiceGrpc;
import io.milvus.grpc.SearchRequest;
import io.milvus.grpc.SearchResults;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.milvus.MilvusVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实 SDK、gRPC 连接和不返回响应的端点，核对 deadline 能触发现有 SQL 兜底。 */
class KnowledgeVectorTimeoutTest {
    @Test
    @Timeout(10)
    void silentRpcFallsBackToSqlWithoutRepeatingTheCall() throws Exception {
        var calls = new AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new MilvusServiceGrpc.MilvusServiceImplBase() {
            @Override public void connect(io.milvus.grpc.ConnectRequest request,
                                          StreamObserver<io.milvus.grpc.ConnectResponse> observer) {
                observer.onNext(io.milvus.grpc.ConnectResponse.newBuilder().setIdentifier(1)
                        .setStatus(io.milvus.grpc.Status.newBuilder().setErrorCode(io.milvus.grpc.ErrorCode.Success)).build());
                observer.onCompleted();
            }

            @Override public void search(SearchRequest request, StreamObserver<SearchResults> observer) {
                calls.incrementAndGet();
                // 故意保持连接且不回包，区别于连接被拒绝和立即抛错。
            }
        }).build().start();
        MilvusServiceClient client = null;
        try {
            var properties = new KnowledgeRagProperties();
            properties.setEnabled(true);
            properties.getMilvus().setHost("127.0.0.1");
            properties.getMilvus().setPort(server.getPort());
            var holder = new KnowledgeVectorStore(properties, mock(ObjectProvider.class));
            client = ReflectionTestUtils.invokeMethod(holder, "buildMilvusClient");
            var embedding = mock(EmbeddingModel.class);
            when(embedding.embed(anyString())).thenReturn(new float[]{1, 0});
            when(embedding.dimensions()).thenReturn(2);
            var vector = MilvusVectorStore.builder(client, embedding).collectionName("timeout_test")
                    .embeddingDimension(2).initializeSchema(false).build();
            var stores = mock(KnowledgeVectorStore.class);
            when(stores.isReady()).thenReturn(true);
            when(stores.getVectorStore()).thenReturn(Optional.of(vector));
            var mapper = mock(KnowledgeReferenceVideoMapper.class);
            var row = new ReferenceVideoRecord();
            row.setVideoId("sql-result");
            row.setTitle("开场案例");
            row.setTier("BENCHMARK");
            row.setSource("manual");
            when(mapper.searchByKeyword(isNull(), isNull(), eq("开场"), anyList(), eq(2))).thenReturn(List.of(row));
            var retrieval = new KnowledgeReferenceRetrievalService(properties, mapper, stores,
                    mock(KnowledgeQueryEnhancer.class), mock(KnowledgeRerankClient.class), mock(KnowledgeHybridStore.class),
                    mock(RuntimeSettingService.class));
            long start = System.nanoTime();
            var response = retrieval.search(new ReferenceVideoSearchRequest("开场", null, null, 2, "NONE"));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(response.mode()).isEqualTo("SQL");
            assertThat(response.items()).extracting(item -> item.videoId()).containsExactly("sql-result");
            assertThat(calls.get()).isEqualTo(1);
            assertThat(elapsed).isBetween(1500L, 6000L);
        } finally {
            if (client != null) client.close();
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
