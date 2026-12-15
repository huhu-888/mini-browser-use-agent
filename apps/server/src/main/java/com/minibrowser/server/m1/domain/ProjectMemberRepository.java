package com.minibrowser.server.m1.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * project_members 的读写口。
 *
 * <p>这里的方法分成两类，语义完全不同，别混用：
 *
 * <ul>
 *   <li>{@code existsByUserIdAndProjectId} —— <b>鉴权判据</b>。项目隔离过滤器只调它，
 *       返回 false 就是 403 {@code project-mismatch}。它必须足够快（走唯一键索引），
 *       因为每个带 {@code X-Project-Id} 的请求都会调一次。</li>
 *   <li>{@code findByUserId} —— <b>列表查询</b>，给 {@code GET /projects} 用。
 *       返回实体而不是只返回 id：列表要展示 {@code role}，只拿 id 还得再查一次。</li>
 * </ul>
 *
 * <p>不提供「按 projectId 列出全部成员」的方法：契约里没有成员列表接口，
 * 加了就有人会问「为什么有这个接口却调不到」。
 */
public interface ProjectMemberRepository extends JpaRepository<ProjectMemberEntity, Long> {

    /**
     * 项目隔离的唯一判据。
     *
     * <p>命中 {@code uq_project_members_user_project} 唯一键，是一次索引查。
     * 不要改成「先 findByUserId 再在内存里过滤」——那样成员多的用户会拖慢每一个请求，
     * 而且过滤漏写一个判断就是越权。
     */
    boolean existsByUserIdAndProjectId(Long userId, String projectId);

    /** {@code GET /projects} 用：取回该用户的全部成员关系。 */
    List<ProjectMemberEntity> findByUserId(Long userId);
}
