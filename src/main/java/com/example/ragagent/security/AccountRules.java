package com.example.ragagent.security;

import java.util.regex.Pattern;

/** 계정 입력 규칙 — 가입·관리자 만들기·첫 실행 마법사가 같은 규칙을 쓴다. */
public final class AccountRules {

    private AccountRules() {}

    /** 10~72자, 영문·숫자·기호 — BCrypt 는 72바이트 뒤를 조용히 버린다. */
    public static final Pattern PASSWORD = Pattern.compile(
            "^(?=.*[a-zA-Z])(?=.*\\d)(?=.*[!@#$%^&*()_+\\-=\\[\\]{};':\"\\\\|,.<>/?`~]).{10,72}$");

    public static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
}
