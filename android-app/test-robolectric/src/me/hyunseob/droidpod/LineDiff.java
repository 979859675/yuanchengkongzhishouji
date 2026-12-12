package me.hyunseob.droidpod;

/** The lines that differ between two texts, for a transcript that shows a screen step by step. */
final class LineDiff {
    private LineDiff() {}

    /**
     * Removed lines with "- ", added lines with "+ ", and before each run of
     * changes the unchanged line above it with "  ". "(nothing changed)" when
     * the texts are the same.
     */
    static String of(String before, String after) {
        String[] a = before.split("\n", -1);
        String[] b = after.split("\n", -1);
        // Longest common subsequence, from the end, so the walk below goes forward.
        int[][] lcs = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--) {
            for (int j = b.length - 1; j >= 0; j--) {
                lcs[i][j] = a[i].equals(b[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int j = 0;
        boolean inChange = false;
        String above = null;
        while (i < a.length || j < b.length) {
            if (i < a.length && j < b.length && a[i].equals(b[j])) {
                above = a[i];
                inChange = false;
                i++;
                j++;
                continue;
            }
            if (!inChange) {
                if (out.length() > 0) out.append("  ...\n");
                if (above != null) out.append("  ").append(above).append('\n');
                inChange = true;
            }
            if (j < b.length && (i == a.length || lcs[i][j + 1] > lcs[i + 1][j])) {
                out.append("+ ").append(b[j++]).append('\n');
            } else {
                out.append("- ").append(a[i++]).append('\n');
            }
        }
        return out.length() == 0 ? "(nothing changed)\n" : out.toString();
    }
}
