package io.lisops.controlplane.task;

import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.validation.TaskTransitionPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 穷举八状态的边界并验证目录参数与跨语言摘要合同。 */
class TaskPolicyTest {
    /** 所有六十四条状态边都与冻结矩阵一致，终态无回退。 */
    @Test void exhaustivelyChecksAllStateEdges() {
        Set<String> normal=Set.of("CREATED:QUEUED","QUEUED:DISPATCHED","DISPATCHED:RUNNING",
                "RUNNING:SUCCEEDED","RUNNING:FAILED","DISPATCHED:FAILED");
        for(TaskStatus from:TaskStatus.values())for(TaskStatus to:TaskStatus.values()) {
            boolean allowed=!from.terminal()&&(to==TaskStatus.TIMED_OUT||to==TaskStatus.CANCELLED||normal.contains(from+":"+to));
            if(allowed)assertThatCode(()->TaskTransitionPolicy.require(from,to)).doesNotThrowAnyException();
            else assertThatThrownBy(()->TaskTransitionPolicy.require(from,to)).isInstanceOf(ApiException.class);
        }
        assertThat(TaskStatus.values()).hasSize(8);
        assertThatThrownBy(()->TaskStatus.valueOf("UNKNOWN")).isInstanceOf(IllegalArgumentException.class);
    }
    /** 命令摘要与线协议固定规范一致，不受Map迭代顺序影响。 */
    @Test void normalizesKnownArgumentsAndComputesWireHash() {
        var policy=new TaskCommandPolicy();
        var snapshot=policy.snapshot("uname",Map.of("args",List.of("-a")),30);
        assertThat(snapshot.commandHash()).isEqualTo(SecuritySecrets.sha256("uname\n1\n-a"));
        assertThat(snapshot.parameters()).isEqualTo(Map.of("args",List.of("-a")));
        assertThat(snapshot.safeRetry()).isTrue();
        assertThat(policy.snapshot("id",Map.of(),1).commandHash()).isEqualTo(SecuritySecrets.sha256("id\n1\n"));
    }
    /** 不接受自由路径、额外字段、注入参数、多个参数及越界期限。 */
    @Test void rejectsArbitraryCommandAndArguments() {
        var policy=new TaskCommandPolicy();
        assertThatThrownBy(()->policy.snapshot("sh",Map.of(),30)).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->policy.snapshot("id",Map.of("executable","/bin/sh"),30)).isInstanceOf(ApiException.class);
        for(Object args:List.of(List.of("; touch marker"),List.of("$(id)"),List.of("-u","-g"),List.of(1),"-u"))
            assertThatThrownBy(()->policy.snapshot("id",Map.of("args",args),30)).isInstanceOf(ApiException.class);
        for(int timeout:List.of(0,301))assertThatThrownBy(()->policy.snapshot("id",Map.of(),timeout)).isInstanceOf(ApiException.class);
    }
}
