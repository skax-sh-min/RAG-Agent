package com.example.ragagent.editor;

import org.springframework.context.MessageSource;

import java.text.MessageFormat;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

/**
 * 편집을 거절하거나 끝내지 못한 까닭 하나. 문구는 메시지 번들에 있고 보는 사람의 언어로 푼다 — 예외에 문장을 적어 던지면 영어 화면에도 한국어가 나온다.
 */
public record Reason(String key, List<Object> args) {

    /** 까닭을 실은 예외 — {@code getMessage()} 는 로그에 쓰는 한국어다. */
    public interface Explained {
        Reason reason();
    }

    public static Reason of(String key, Object... args) {
        return new Reason(key, List.of(args));
    }

    /** @param messages 없으면(스프링 없이 도는 테스트) 한국어 */
    public String in(MessageSource messages, Locale locale) {
        return messages == null ? korean() : messages.getMessage(key, args.toArray(), locale);
    }

    public String korean() {
        String text = ResourceBundle.getBundle("messages", Locale.KOREAN).getString(key);
        return args.isEmpty() ? text : new MessageFormat(text, Locale.KOREAN).format(args.toArray());
    }

    /** 화면에 보일 까닭 — 까닭을 싣지 않은 예외는 메시지 그대로. */
    public static String of(Throwable e, MessageSource messages, Locale locale) {
        return e instanceof Explained x ? x.reason().in(messages, locale) : e.getMessage();
    }
}
