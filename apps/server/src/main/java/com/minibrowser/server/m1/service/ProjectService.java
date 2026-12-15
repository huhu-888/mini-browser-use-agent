package com.minibrowser.server.m1.service;

import com.minibrowser.server.contract.model.CreateProjectRequest;
import com.minibrowser.server.contract.model.ErrorCode;
import com.minibrowser.server.contract.model.ProjectList;
import com.minibrowser.server.contract.model.ProjectSummary;
import com.minibrowser.server.m1.domain.ProjectEntity;
import com.minibrowser.server.m1.domain.ProjectMemberEntity;
import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import com.minibrowser.server.m1.domain.ProjectRepository;
import com.minibrowser.server.m1.error.ProblemException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目列表与创建。
 *
 * <p><b>列表只查 {@code project_members}</b>：用户能看到哪些项目，完全由成员关系决定，
 * 不看 {@code projects} 表里有什么。否则任何能拿到 UUID 的人都能列出别人的项目。
 *
 * <p><b>创建时同一个事务里插 OWNER 行</b>：只建项目不插成员，创建者立刻就会
 * 在 {@code GET /projects} 里看不到自己刚建的项目，接着调任何带 {@code X-Project-Id}
 * 的接口都是 403。两件事必须同成同败。
 */
@Service
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository memberRepository;

    public ProjectService(ProjectRepository projectRepository,
                          ProjectMemberRepository memberRepository) {
        this.projectRepository = projectRepository;
        this.memberRepository = memberRepository;
    }

    /** 当前用户参与的项目；不是成员的一个都看不到（契约 ProjectList.items 的说明）。 */
    @Transactional(readOnly = true)
    public ProjectList list(long userId) {
        List<ProjectMemberEntity> memberships = memberRepository.findByUserId(userId);
        if (memberships.isEmpty()) {
            return new ProjectList().items(List.of());
        }

        Map<String, String> roleByProject = new HashMap<>();
        for (ProjectMemberEntity membership : memberships) {
            roleByProject.put(membership.getProjectId(), membership.getRole());
        }

        // 按创建时间再按名称排序：findAllById 的返回顺序由数据库决定，
        // 不排序的话前端每次刷新看到的项目顺序都可能不同。
        List<ProjectSummary> items = projectRepository.findAllById(roleByProject.keySet()).stream()
                .sorted(Comparator.comparing(ProjectEntity::getCreatedAt)
                        .thenComparing(ProjectEntity::getName))
                .map(project -> new ProjectSummary()
                        .id(project.getId())
                        .name(project.getName())
                        .role(toRole(roleByProject.get(project.getId()))))
                .toList();

        return new ProjectList().items(items);
    }

    /** 建项目 + 同事务插入 OWNER 成员行。 */
    @Transactional
    public ProjectSummary create(long userId, CreateProjectRequest request) {
        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty()) {
            throw new ProblemException(400, ErrorCode.INVALID_ARGUMENT,
                    "项目名称去掉首尾空格后不能为空");
        }

        // UUID 由应用层生成而不是数据库：同一个事务里要立刻拿这个 id 去插成员行，
        // 等数据库回填就得多一次往返，失败了还会留下"有项目没成员"的孤儿行。
        String projectId = UUID.randomUUID().toString();

        ProjectEntity project = ProjectEntity.newProject();
        project.setId(projectId);
        project.setName(name);
        projectRepository.save(project);

        ProjectMemberEntity owner = ProjectMemberEntity.newMember();
        owner.setUserId(userId);
        owner.setProjectId(projectId);
        owner.setRole(ProjectSummary.RoleEnum.OWNER.getValue());
        memberRepository.save(owner);

        return new ProjectSummary()
                .id(projectId)
                .name(name)
                .role(ProjectSummary.RoleEnum.OWNER);
    }

    private static ProjectSummary.RoleEnum toRole(String role) {
        // 库里是 VARCHAR 且不加 CHECK（schema.sql 头部第 4 条），值域靠这里收口。
        // 读到不认识的值说明有人绕过应用写了库，按 MEMBER 处理比让整个列表 500 更合理。
        try {
            return ProjectSummary.RoleEnum.fromValue(role);
        } catch (IllegalArgumentException ex) {
            return ProjectSummary.RoleEnum.MEMBER;
        }
    }
}
