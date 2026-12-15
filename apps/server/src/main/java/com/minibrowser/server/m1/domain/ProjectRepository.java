package com.minibrowser.server.m1.domain;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * projects 的读写口。
 *
 * <p>{@code GET /projects} 走的是「按当前用户查他参与的项目」，不是这里的方法——
 * 那条查询要联 project_members，放在 {@link ProjectMemberRepository#findProjectIdsByUserId(Long)}，
 * 由 Service 拿 id 列表再查 projects。原因：M1 一期只有两表关联，
 * 用 JPQL 联查完全够，不必为它引入 {@code @ManyToMany} 映射；
 * 引入关联映射后，「删除成员是否连带删项目」这类级联语义会被 Hibernate 接管，
 * 而合同里根本没有删除功能，多出来的级联行为只会误伤。
 */
public interface ProjectRepository extends JpaRepository<ProjectEntity, String> {
}
