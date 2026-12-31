package io.nebula.data.persistence.service.impl;

import io.nebula.data.persistence.mapper.BaseMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@Timeout(3)
class BatchProcessTest {
    private final ServiceImpl<BaseMapper<Integer>, Integer> service = new ServiceImpl<>();

    @Test
    void nonPositiveSizeNeverReachesProcessor() {
        for (int size : List.of(0, -1, Integer.MIN_VALUE)) {
            for (List<Integer> input : java.util.Arrays.asList(null, List.<Integer>of(), List.of(1))) {
                assertThatIllegalArgumentException().isThrownBy(() -> service.batchProcess(input, size, batch -> {
                    throw new AssertionError("非法批次不应执行回调");
                })).withMessageContaining("batchSize");
            }
        }
    }

    @Test
    void returnsFirstResultAndProcessesEveryElementOnce() {
        var input = List.of(1, 2, 3, 4);
        for (int size : List.of(1, 2, 3, Integer.MAX_VALUE)) {
            var batches = new ArrayList<List<Integer>>();
            Integer first = service.batchProcess(input, size, batch -> {
                batches.add(List.copyOf(batch));
                return batch.iterator().next();
            });
            assertThat(first).isOne();
            assertThat(batches.stream().flatMap(Collection::stream).toList()).isEqualTo(input);
            assertThat(batches).hasSize((input.size() - 1) / size + 1);
            assertThat(batches).allSatisfy(batch -> assertThat(batch).hasSizeBetween(1, size));
        }
    }

    @Test
    void emptyInputStillInvokesOneEmptyBatchAndFirstNullIsPreserved() {
        var calls = new AtomicInteger();
        for (var input : java.util.Arrays.asList(null, List.<Integer>of())) {
            Integer result = service.batchProcess(input, 2, batch -> {
                assertThat(batch).isEmpty();
                return calls.incrementAndGet();
            });
            assertThat(result).isEqualTo(calls.get());
        }
        assertThat(calls).hasValue(2);
        Integer first = service.batchProcess(List.of(1, 2), 1, batch -> batch.contains(1) ? null : 2);
        assertThat(first).isNull();
    }
}
