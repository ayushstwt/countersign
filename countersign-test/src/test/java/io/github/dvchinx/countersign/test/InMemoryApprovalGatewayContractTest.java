package io.github.dvchinx.countersign.test;

import io.github.dvchinx.countersign.core.approval.InMemoryApprovalGateway;
import io.github.dvchinx.countersign.core.model.ApprovalRequest;
import io.github.dvchinx.countersign.core.spi.ApprovalGateway;
import org.jspecify.annotations.Nullable;

class InMemoryApprovalGatewayContractTest extends ApprovalGatewayContract {

    private final InMemoryApprovalGateway gateway = new InMemoryApprovalGateway();

    @Override
    protected ApprovalGateway gateway() {
        return gateway;
    }

    // The returned boolean is ignored: it is false for a withdrawn request, which the contract answers on purpose.

    @Override
    protected void approve(ApprovalRequest request, String approver) {
        gateway.approve(request.invocation().id(), approver);
    }

    @Override
    protected void reject(ApprovalRequest request, String approver, @Nullable String reason) {
        gateway.reject(request.invocation().id(), approver, reason);
    }
}
