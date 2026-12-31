package io.nebula.task.execution;

import io.nebula.task.core.*;
import io.nebula.task.autoconfigure.TaskProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 任务执行引擎
 * 负责任务的执行、监控和管理
 */
public class TaskEngine {
    
    private static final Logger logger = LoggerFactory.getLogger(TaskEngine.class);
    
    @Autowired
    private TaskRegistry taskRegistry;
    
    private final ExecutorService threadPool;
    private final int maxCompleted;
    private final int maxChars;
    private final LinkedHashSet<Integer> completedLogs = new LinkedHashSet<>();

    public TaskEngine() {
        this(new TaskProperties());
    }

    public TaskEngine(TaskProperties properties) {
        TaskProperties.Executor executor = properties.getExecutor();
        this.maxCompleted = properties.getLog().getMaxCompleted();
        this.maxChars = properties.getLog().getMaxChars();
        if (maxCompleted < 0 || maxChars <= 0) {
            throw new IllegalArgumentException("nebula.task.log 要求 max-completed >= 0 且 max-chars > 0");
        }
        int capacity = executor.getQueueCapacity();
        String prefix = executor.getThreadNamePrefix();
        if (capacity < 0 || prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("任务队列容量不能为负，线程名前缀不能为空");
        }
        BlockingQueue<Runnable> queue = capacity == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(capacity);
        this.threadPool = new ThreadPoolExecutor(executor.getCorePoolSize(), executor.getMaxPoolSize(),
                executor.getKeepAliveSeconds(), TimeUnit.SECONDS, queue, r -> {
                    Thread thread = new Thread(r);
                    thread.setName(prefix + thread.threadId());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 正在运行的任务
     */
    private final Map<String, TaskExecutionInfo> runningTasks = new ConcurrentHashMap<>();
    
    /**
     * 日志存储 - 临时存储任务日志
     */
    private final Map<Integer, DefaultTaskLogger> logStorage = new ConcurrentHashMap<>();
    
    /**
     * 同步执行任务
     * 
     * @param taskName 任务名称
     * @param parameters 任务参数
     * @param logId 日志ID
     * @param logDateTime 日志时间
     * @return 执行结果
     */
    public TaskResult executeSync(String taskName, Map<String, Object> parameters, 
                                 int logId, long logDateTime) {
        
        TaskExecutor executor = taskRegistry.findExecutor(taskName);
        if (executor == null) {
            String errorMsg = "找不到任务执行器: " + taskName;
            logger.error(errorMsg);
            return TaskResult.failure(taskName, taskName, errorMsg);
        }
        
        // 创建执行上下文
        DefaultTaskLogger taskLogger = new DefaultTaskLogger(logId, logDateTime, maxChars);

        TaskContext context = TaskContext.builder()
                .taskId(String.valueOf(logId))
                .taskName(taskName)
                .taskType(TaskType.MANUAL)
                .executionMode(ExecutionMode.MANUAL)
                .parameters(parameters)
                .logger(taskLogger)
                .logId(logId)
                .logDateTime(logDateTime)
                .build();
        
        return executeWithLog(executor, context, taskLogger);
    }
    
    /**
     * 异步执行任务
     * 
     * @param taskName 任务名称
     * @param parameters 任务参数
     * @param logId 日志ID
     * @param logDateTime 日志时间
     */
    public void executeAsync(String taskName, Map<String, Object> parameters, 
                            int logId, long logDateTime) {
        
        TaskExecutor executor = taskRegistry.findExecutor(taskName);
        if (executor == null) {
            logger.error("找不到任务执行器: {}", taskName);
            return;
        }
        
        // 先占用任务名，覆盖排队到工作线程启动之间的窗口。
        TaskExecutionInfo execution = new TaskExecutionInfo(taskName, LocalDateTime.now());
        if (runningTasks.putIfAbsent(taskName, execution) != null) {
            logger.warn("任务 {} 正在执行，跳过此次调度", taskName);
            return;
        }

        try {
            DefaultTaskLogger taskLogger = new DefaultTaskLogger(logId, logDateTime, maxChars);
            TaskContext context = TaskContext.builder()
                    .taskId(String.valueOf(logId))
                    .taskName(taskName)
                    .taskType(TaskType.SCHEDULED)
                    .executionMode(ExecutionMode.SCHEDULED)
                    .parameters(parameters)
                    .logger(taskLogger)
                    .logId(logId)
                    .logDateTime(logDateTime)
                    .build();

            threadPool.execute(() -> {
                try {
                    executeWithLog(executor, context, taskLogger);
                } finally {
                    runningTasks.remove(taskName, execution);
                }
            });
        } catch (RuntimeException | Error failure) {
            runningTasks.remove(taskName, execution);
            throw failure;
        }
    }

    private TaskResult executeWithLog(TaskExecutor executor, TaskContext context, DefaultTaskLogger taskLogger) {
        int id = taskLogger.getLogId();
        synchronized (completedLogs) {
            completedLogs.remove(id);
            logStorage.put(id, taskLogger);
        }
        try {
            return executeTask(executor, context);
        } finally {
            synchronized (completedLogs) {
                // 任务执行期间可能已清理日志，或有另一次执行复用了这个 ID。
                if (logStorage.get(id) == taskLogger) {
                    completedLogs.add(id);
                    if (completedLogs.size() > maxCompleted) {
                        logStorage.remove(completedLogs.removeFirst());
                    }
                }
            }
        }
    }

    /**
     * 执行任务的核心逻辑
     * 
     * @param executor 任务执行器
     * @param context 任务上下文
     * @return 执行结果
     */
    private TaskResult executeTask(TaskExecutor executor, TaskContext context) {
        LocalDateTime startTime = LocalDateTime.now();
        TaskResult result = null;
        
        try {
            logger.info("开始执行任务: {} [{}]", context.getTaskName(), context.getExecutionMode());
            context.getLogger().info("任务开始执行: %s", context.getTaskName());
            
            // 执行前置操作
            executor.beforeExecute(context);
            
            // 执行任务
            result = executor.execute(context);
            
            if (result == null) {
                result = TaskResult.success(context);
            }
            
            // 更新执行时间
            LocalDateTime endTime = LocalDateTime.now();
            long duration = java.time.Duration.between(startTime, endTime).toMillis();
            
            result = TaskResult.builder()
                    .taskId(result.getTaskId())
                    .taskName(result.getTaskName())
                    .success(result.isSuccess())
                    .message(result.getMessage())
                    .data(result.getData())
                    .startTime(startTime)
                    .endTime(endTime)
                    .duration(duration)
                    .exception(result.getException())
                    .build();
            
            // 执行后置操作
            executor.afterExecute(context, result);
            
            if (result.isSuccess()) {
                logger.info("任务执行成功: {} - {} [耗时: {}ms]", 
                    context.getTaskName(), result.getMessage(), duration);
                context.getLogger().info("任务执行成功，耗时: %dms", duration);
            } else {
                logger.warn("任务执行失败: {} - {}", context.getTaskName(), result.getMessage());
                context.getLogger().error("任务执行失败: %s", result.getMessage());
            }
            
        } catch (Exception e) {
            LocalDateTime endTime = LocalDateTime.now();
            long duration = java.time.Duration.between(startTime, endTime).toMillis();
            
            logger.error("任务执行异常: {} [耗时: {}ms]", context.getTaskName(), duration, e);
            context.getLogger().error("任务执行异常: %s", e.getMessage(), e);
            
            // 调用异常处理
            result = executor.handleException(context, e);
            if (result == null) {
                result = TaskResult.failure(context, e);
            }
            
            // 更新时间信息
            result = TaskResult.builder()
                    .taskId(result.getTaskId())
                    .taskName(result.getTaskName())
                    .success(false)
                    .message(result.getMessage())
                    .data(result.getData())
                    .startTime(startTime)
                    .endTime(endTime)
                    .duration(duration)
                    .exception(e)
                    .build();
        }
        
        return result;
    }
    
    /**
     * 获取任务日志
     * 
     * @param logId 日志ID
     * @return 日志内容
     */
    public String getTaskLog(int logId) {
        DefaultTaskLogger taskLogger = logStorage.get(logId);
        return taskLogger != null ? taskLogger.getLogContent() : "";
    }
    
    /**
     * 获取任务日志行数
     * 
     * @param logId 日志ID
     * @return 日志行数
     */
    public int getTaskLogLines(int logId) {
        DefaultTaskLogger taskLogger = logStorage.get(logId);
        return taskLogger != null ? taskLogger.getLogLines() : 0;
    }
    
    /**
     * 清理过期日志
     * 
     * @param logId 日志ID
     */
    public void cleanupLog(int logId) {
        synchronized (completedLogs) {
            completedLogs.remove(logId);
            logStorage.remove(logId);
        }
    }
    
    /**
     * 检查任务是否正在运行
     * 
     * @param taskName 任务名称
     * @return 是否正在运行
     */
    public boolean isTaskRunning(String taskName) {
        return runningTasks.containsKey(taskName);
    }
    
    /**
     * 获取正在运行的任务数量
     * 
     * @return 运行中任务数量
     */
    public int getRunningTaskCount() {
        return runningTasks.size();
    }
    
    /**
     * 关闭执行引擎
     */
    public void shutdown() {
        threadPool.shutdown();
        logger.info("任务执行引擎停止接收新任务，已提交任务继续执行");
    }
    
    /**
     * 任务执行信息
     */
    private static class TaskExecutionInfo {
        private final String taskName;
        private final LocalDateTime startTime;
        
        public TaskExecutionInfo(String taskName, LocalDateTime startTime) {
            this.taskName = taskName;
            this.startTime = startTime;
        }
        
        public String getTaskName() { return taskName; }
        public LocalDateTime getStartTime() { return startTime; }
    }
}
