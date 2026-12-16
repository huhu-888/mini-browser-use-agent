package com.minibrowser.server.m6.profile;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Profile 的数据库访问。
 *
 * <p>Spring Data 会按方法名自动生成 SQL，不需要自己写实现。
 * 只有 casUpdateStorage 是手写 JPQL，因为“比较版本 + 更新”必须一条语句原子完成。
 */
public interface ProfileRepository extends JpaRepository<ProfileEntity, String> {

    /** 列表：只查未删除的，按更新时间倒序。 */
    List<ProfileEntity> findByProjectIdAndDeletedAtIsNullOrderByUpdatedAtDesc(String projectId);

    /** 详情：只查未删除的；已删除的返回空，由 service 转成 410。 */
    Optional<ProfileEntity> findByIdAndDeletedAtIsNull(String id);

    /** 新建时检查同项目下是否已有同名、未删除的档案。 */
    boolean existsByProjectIdAndNameAndDeletedAtIsNull(String projectId, String name);

    /**
     * 写新版本：只有 current_version 还等于 expectedVersion 时才成功。
     *
     * @return 1 = 抢到了，新版本号 = expectedVersion + 1；
     *         0 = 被别人改过 / 已删除 / 不存在，由 service 区分 409 / 410 / 404。
     */
    @Modifying(clearAutomatically = true)
    @Query("""
            update ProfileEntity p
               set p.currentVersion = p.currentVersion + 1,
                   p.keyVersion = :keyVersion,
                   p.status = :status,
                   p.profileRef = :profileRef,
                   p.updatedAt = :now,
                   p.retentionUntil = :retentionUntil
             where p.id = :id
               and p.currentVersion = :expectedVersion
               and p.deletedAt is null
            """)
    int casUpdateStorage(@Param("id") String id,
                         @Param("expectedVersion") int expectedVersion,
                         @Param("keyVersion") int keyVersion,
                         @Param("status") ProfileStatus status,
                         @Param("profileRef") String profileRef,
                         @Param("now") Instant now,
                         @Param("retentionUntil") Instant retentionUntil);

    /** janitor 用：列出全部档案（含已软删的），据 currentVersion / deletedAt / retentionUntil 判断密文对象去留。 */
    List<ProfileEntity> findAllByOrderByIdAsc();

    /**
     * 写新版本前先把同一行锁住，保证“先写对象、再更新行”时不会出现两个并发
     * PUT 争抢同一个 vN 对象 key，导致落败方覆盖赢家的密文。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ProfileEntity p where p.id = :id")
    Optional<ProfileEntity> findWithLockById(@Param("id") String id);
}
