// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Arrays;

/** Source-file launcher for the detekt guard, using detekt 1.23.8's PathMatchers.kt semantics. */
class DetektGlobMatches {
    public static void main(String[] args) {
        int pathCount = Integer.parseInt(args[0]);
        Path[] paths = Arrays.stream(args, 1, pathCount + 1).map(Path::of).toArray(Path[]::new);
        for (int index = pathCount + 1; index < args.length; index++) {
            String pattern = args[index];
            String syntax = pattern.split(":", 2)[0];
            if (syntax.equals("regex")) {
                throw new IllegalArgumentException("detekt only supports glob patterns");
            }
            String glob = syntax.equals("glob") ? pattern : "glob:" + pattern;
            var matcher = FileSystems.getDefault().getPathMatcher(glob);
            if (Arrays.stream(paths).anyMatch(matcher::matches)) {
                System.out.println(index - pathCount - 1);
            }
        }
    }
}
