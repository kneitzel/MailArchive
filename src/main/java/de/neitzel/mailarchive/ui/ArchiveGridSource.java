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

final class ArchiveGridSource implements GridSource<String, ArchiveIndex.Hit> {
    private static final SourceCapabilities CAPABILITIES = new SourceCapabilities(true, false, 250);

    private final ArchiveIndex index;
    private final ExecutorService executor;

    private final ArchiveIndex.Criteria criteria;

    ArchiveGridSource(ArchiveIndex index, ExecutorService executor, ArchiveIndex.Criteria criteria) {
        this.index = index;
        this.executor = executor;
        this.criteria = criteria;
    }

    @Override
    public SourceCapabilities capabilities() {
        return CAPABILITIES;
    }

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
