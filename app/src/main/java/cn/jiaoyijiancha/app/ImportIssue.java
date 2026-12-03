package cn.jiaoyijiancha.app;

import java.io.IOException;

/** A fixed user-facing error which never contains imported data or a provider path. */
final class ImportIssue extends IOException {
    ImportIssue(String message) {
        super(message);
    }
}
