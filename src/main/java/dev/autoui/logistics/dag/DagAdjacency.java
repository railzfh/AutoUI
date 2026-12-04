package dev.autoui.logistics.dag;

/** Compressed sparse rows of dense indices, in the supplied encounter order within each row. */
record DagAdjacency(int[] offsets, int[] entries) {
    int start(int row) { return offsets[row]; }
    int end(int row) { return offsets[row + 1]; }
    int at(int position) { return entries[position]; }

    static DagAdjacency group(int rowCount, int[] rowByIndex, int[] encounterOrder, CompileBudget budget) {
        var offsets = budget.ints(Math.addExact(rowCount, 1));
        for (int row : rowByIndex) {
            budget.work(1);
            offsets[row + 1]++;
        }
        for (int i = 1; i < offsets.length; i++) {
            budget.work(1);
            offsets[i] += offsets[i - 1];
        }
        budget.reserve(offsets.length);
        var cursor = offsets.clone();
        var entries = budget.ints(rowByIndex.length);
        for (int i = 0; i < entries.length; i++) {
            budget.work(1);
            int index = encounterOrder == null ? i : encounterOrder[i];
            entries[cursor[rowByIndex[index]]++] = index;
        }
        budget.checkpoint();
        return new DagAdjacency(offsets, entries);
    }
}
