package de.neitzel.mailarchive.ui;

import de.neitzel.grid.GridQuery;
import de.neitzel.grid.GridRow;
import de.neitzel.grid.GridSource;
import de.neitzel.grid.PageRequest;
import de.neitzel.grid.PageResult;
import de.neitzel.grid.SortKey;
import de.neitzel.grid.SourceCapabilities;
import de.neitzel.mailarchive.archive.ArchiveIndex;

import java.sql.SQLException;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;

/** Translates paged DataGrid requests into queries against the archive search index. */
final class ArchiveGridSource implements GridSource<String, ArchiveIndex.Hit> {
    /** Capabilities used by archive grid source. */
    private static final SourceCapabilities CAPABILITIES = new SourceCapabilities(true, false, 250);

    /** Search index for the active mail archive. */
    private final ArchiveIndex index;
    /** Executor for background archive grid source work. */
    private final ExecutorService executor;

    /** Folder scope and search expression. */
    private final ArchiveIndex.Criteria criteria;

    /**
     * Initializes the archive grid source with the supplied index.
     *
     * @param index local mail search index and account scope for this synchronization
     * @param executor worker used to schedule background work
     * @param criteria folder scope and search expression
     */
    ArchiveGridSource(ArchiveIndex index, ExecutorService executor, ArchiveIndex.Criteria criteria) {
        this.index = index;
        this.executor = executor;
        this.criteria = criteria;
    }

    /** {@inheritDoc} */
    @Override
    public SourceCapabilities capabilities() {
        return CAPABILITIES;
    }

    /** {@inheritDoc} */
    @Override
    public QueryExecution<String, ArchiveIndex.Hit> query(GridQuery query) {
        capabilities().validate(query.page());
        var page = (PageRequest.Paged) query.page();
        var result = new CompletableFuture<PageResult<String, ArchiveIndex.Hit>>();
        var task = executor.submit(() -> {
            try {
                result.complete(fetch(query, page));
            } catch (SQLException | RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        });
        return new QueryExecution<>() {
            @Override
            public CompletionStage<PageResult<String, ArchiveIndex.Hit>> result() {
                return result;
            }

            @Override
            public void cancel() {
                result.cancel(false);
                task.cancel(true);
            }
        };
    }

    /**
     * Maps DataGrid sort and page parameters to an archive search and returns the matching rows.
     *
     * @param query search expression or prepared query
     * @param page page being requested or displayed
     * @return requested page of matching messages with the query's sorting and available total
     * @throws SQLException if the archive catalog cannot execute the database operation
     */
    private PageResult<String, ArchiveIndex.Hit> fetch(GridQuery query, PageRequest.Paged page)
            throws SQLException {
        var order = query.sort().stream().map(sort -> new ArchiveIndex.Order(
                ArchiveIndex.SortField.valueOf(sort.columnId()), sort.direction() == SortKey.Direction.ASCENDING))
                .toList();
        var found = index.search(criteria, order, page.offset(), page.pageSize());
        var rows = found.hits().stream().map(hit -> new GridRow<>(hit.key(), hit)).toList();
        return new PageResult<>(page, rows, OptionalLong.of(found.total()),
                found.total() - page.offset() > page.pageSize());
    }
}
