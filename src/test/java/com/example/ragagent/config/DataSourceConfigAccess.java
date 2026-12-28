package com.example.ragagent.config;

import java.nio.file.Path;

/** 다른 패키지의 테스트가 {@code DataSourceConfig.verifyWritable} 을 부르는 문. */
public final class DataSourceConfigAccess {
    private DataSourceConfigAccess() {}

    public static void verify(Path dir) {
        DataSourceConfig.verifyWritable(dir);
    }
}
