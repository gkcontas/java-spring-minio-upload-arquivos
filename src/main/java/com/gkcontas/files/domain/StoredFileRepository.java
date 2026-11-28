package com.gkcontas.files.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface StoredFileRepository extends JpaRepository<StoredFile, UUID> {

    /** PENDING -> AVAILABLE only once: the client's complete and the reconciler may race. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StoredFile f
               set f.status = com.gkcontas.files.domain.FileStatus.AVAILABLE,
                   f.sizeBytes = :size, f.etag = :etag, f.completedAt = :now
             where f.id = :id and f.status = com.gkcontas.files.domain.FileStatus.PENDING
            """)
    int markAvailable(@Param("id") UUID id, @Param("size") long size, @Param("etag") String etag,
                      @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StoredFile f
               set f.status = com.gkcontas.files.domain.FileStatus.EXPIRED, f.deletedAt = :now
             where f.id = :id and f.status = com.gkcontas.files.domain.FileStatus.PENDING
            """)
    int markExpired(@Param("id") UUID id, @Param("now") Instant now);

    /** Legal hold is checked in the same statement that deletes: no window between check and write. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StoredFile f
               set f.status = com.gkcontas.files.domain.FileStatus.DELETED, f.deletedAt = :now
             where f.id = :id and f.status = com.gkcontas.files.domain.FileStatus.AVAILABLE
               and f.legalHold = false
            """)
    int markDeleted(@Param("id") UUID id, @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StoredFile f set f.legalHold = :enabled
             where f.id = :id and f.status = com.gkcontas.files.domain.FileStatus.AVAILABLE
            """)
    int setLegalHold(@Param("id") UUID id, @Param("enabled") boolean enabled);

    @Query("""
            select f from StoredFile f
             where f.status = com.gkcontas.files.domain.FileStatus.PENDING and f.uploadDeadline < :now
             order by f.uploadDeadline
            """)
    List<StoredFile> findPendingPastDeadline(@Param("now") Instant now, Limit limit);

    /** Expired retention, never under legal hold: flips them to DELETED in one statement. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StoredFile f
               set f.status = com.gkcontas.files.domain.FileStatus.DELETED, f.deletedAt = :now
             where f.status = com.gkcontas.files.domain.FileStatus.AVAILABLE
               and f.legalHold = false and f.retainUntil < :now
            """)
    int expireRetention(@Param("now") Instant now);

    @Query("""
            select f from StoredFile f
             where f.status in (com.gkcontas.files.domain.FileStatus.DELETED,
                                com.gkcontas.files.domain.FileStatus.EXPIRED)
               and f.objectRemovedAt is null
             order by f.deletedAt
            """)
    List<StoredFile> findObjectsToRemove(Limit limit);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update StoredFile f set f.objectRemovedAt = :now where f.objectKey in :keys")
    int markObjectsRemoved(@Param("keys") Collection<String> keys, @Param("now") Instant now);

    @Query("select f.objectKey from StoredFile f where f.objectKey in :keys")
    List<String> findExistingKeys(@Param("keys") Collection<String> keys);
}
