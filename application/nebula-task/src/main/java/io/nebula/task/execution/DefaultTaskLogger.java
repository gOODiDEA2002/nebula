package io.nebula.task.execution;

import io.nebula.task.autoconfigure.TaskProperties;
import io.nebula.task.core.TaskLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MessageFormatter;

import java.util.ArrayDeque;

/**
 * 默认任务日志实现
 * 同时输出到标准日志和内存缓冲区
 */
public class DefaultTaskLogger implements TaskLogger {
    
    private static final Logger logger = LoggerFactory.getLogger(DefaultTaskLogger.class);
    
    private final int logId;
    private final long logDateTime;
    private final int maxChars;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private int chars;
    private boolean truncated;

    public DefaultTaskLogger(int logId, long logDateTime) {
        this(logId, logDateTime, TaskProperties.Log.DEFAULT_MAX_CHARS);
    }

    DefaultTaskLogger(int logId, long logDateTime, int maxChars) {
        this.logId = logId;
        this.logDateTime = logDateTime;
        this.maxChars = maxChars;
    }

    @Override
    public void info(String message, Object... args) {
        FormattingTuple tuple = MessageFormatter.format(message, args);
        String formattedMessage = tuple.getMessage();
        
        // 输出到标准日志
        logger.info(formattedMessage);
        
        // 保存到内存缓冲区
        appendToBuffer("INFO", formattedMessage);
    }
    
    @Override
    public void warn(String message, Object... args) {
        FormattingTuple tuple = MessageFormatter.format(message, args);
        String formattedMessage = tuple.getMessage();
        
        // 输出到标准日志
        logger.warn(formattedMessage);
        
        // 保存到内存缓冲区
        appendToBuffer("WARN", formattedMessage);
    }
    
    @Override
    public void error(String message, Object... args) {
        FormattingTuple tuple = MessageFormatter.format(message, args);
        String formattedMessage = tuple.getMessage();
        
        // 输出到标准日志
        logger.error(formattedMessage);
        
        // 保存到内存缓冲区
        appendToBuffer("ERROR", formattedMessage);
    }
    
    @Override
    public void error(String message, Throwable throwable) {
        // 输出到标准日志
        logger.error(message, throwable);
        
        // 保存到内存缓冲区
        appendToBuffer("ERROR", message + " - " + throwable.getMessage());
        
        // 添加堆栈跟踪
        if (throwable != null) {
            for (StackTraceElement element : throwable.getStackTrace()) {
                appendToBuffer("ERROR", "    at " + element.toString());
            }
        }
    }
    
    @Override
    public synchronized String getLogContent() {
        StringBuilder text = new StringBuilder(chars + (truncated ? 1 : 0));
        if (truncated) {
            text.append('…');
        }
        lines.forEach(text::append);
        return text.toString();
    }

    @Override
    public int getLogLines() {
        return (int) getLogContent().lines().count();
    }

    public int getLogId() {
        return logId;
    }
    
    public long getLogDateTime() {
        return logDateTime;
    }
    
    // 按行淘汰，只有保留部分首行时才复制其后缀，不让一次超长输出撑大常驻缓冲。
    private synchronized void appendToBuffer(String level, String message) {
        String line = "[" + level + "] " + message + System.lineSeparator();
        lines.addLast(line);
        chars += line.length();
        if (chars > maxChars) {
            truncated = true;
        }
        int limit = truncated ? maxChars - 1 : maxChars;
        while (chars > limit) {
            String oldest = lines.removeFirst();
            chars -= oldest.length();
            int start = oldest.length() - (limit - chars);
            if (start < oldest.length()) {
                if (Character.isLowSurrogate(oldest.charAt(start))) {
                    start++;
                }
                if (start < oldest.length()) {
                    lines.addFirst(oldest.substring(start));
                    chars += oldest.length() - start;
                }
            }
        }
    }

    public synchronized void clear() {
        lines.clear();
        chars = 0;
        truncated = false;
    }
}
