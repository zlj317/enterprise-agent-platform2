package com.railway.agent.common;

import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import org.springframework.core.task.TaskDecorator;

/** 将提交任务时的身份复制到工作线程，并在完成后清除。 */
public class ContextTaskDecorator implements TaskDecorator {
    /** 包装异步任务，确保租户和追踪信息不丢失。 */
    @Override
    public Runnable decorate(Runnable runnable) {
        CallContext context = CallContextHolder.current();
        return () -> {
            CallContextHolder.set(context);
            try {
                runnable.run();
            } finally {
                CallContextHolder.clear();
            }
        };
    }
}
