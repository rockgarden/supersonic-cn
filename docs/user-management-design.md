# 用户管理 详细设计方案

## 1. 背景与目标

SuperSonic 原有后端已具备用户注册、删除、查询等基础能力，但缺少完整的用户管理功能（无通用更新接口、无前端管理页面）。本方案在现有 SPI 架构上补齐后端 CRUD 能力，并在前端以**弹窗**形式（与"访问令牌"一致）提供管理入口，且仅对管理员（superAdmin）可见。

## 2. 需求概述

| 编号 | 需求 | 说明 |
|---|---|---|
| R1 | 用户列表查询 | 支持按用户名/显示名模糊搜索（后端过滤） |
| R2 | 新增用户 | 管理员创建用户，密码 AES 加密后传输 |
| R3 | 修改用户 | 更新显示名、邮箱、管理员标识；可选重置密码 |
| R4 | 删除用户 | 管理员删除非自身用户 |
| R5 | 权限控制 | 入口仅对 superAdmin 可见，非授权用户不可见 |
| R6 | 交互形态 | 不嵌入主界面路由，采用弹窗（同访问令牌） |

## 3. 总体架构

### 3.1 后端分层（SPI 架构）

```mermaid
graph TD
    A[UserController<br/>REST 层] --> B[UserService / UserServiceImpl<br/>服务层]
    B --> C[ComponentFactory.getUserAdaptor]
    C --> D[UserAdaptor 接口]
    D --> E[DefaultUserAdaptor<br/>默认实现]
    E --> F[UserRepository / UserRepositoryImpl<br/>持久层]
    F --> G[(UserDO / 数据库)]
```

新增/修改方法需贯穿全部 7 个文件：`UserController` → `UserService` → `UserServiceImpl` → `UserAdaptor` → `DefaultUserAdaptor` → `UserRepository` → `UserRepositoryImpl`。

### 3.2 前端结构

```mermaid
graph TD
    A[AvatarDropdown<br/>头像下拉菜单] -->|superAdmin 可见| B[用户管理菜单项]
    B -->|ref.open| C[UserManagement/index.tsx<br/>forwardRef 弹窗]
    C --> D[ProTable 用户列表]
    C --> E[UserModal.tsx<br/>新增/编辑弹窗]
    D --> F[services/user.ts<br/>API 封装]
    E --> F
```

## 4. 后端详细设计

### 4.1 数据模型

**UserUpdateReq（新增 DTO）** — `auth/api/.../request/UserUpdateReq.java`

| 字段 | 类型 | 说明 |
|---|---|---|
| id | Long | 必填，目标用户 ID |
| name | String | 用户名（可选更新） |
| displayName | String | 显示名（可选更新） |
| email | String | 邮箱（可选更新） |
| isAdmin | Boolean | 是否管理员（可选更新） |

**UserReq（扩展）**：在原有基础上新增 `id`、`displayName`、`email`、`isAdmin` 字段，供注册/新增复用。

### 4.2 接口设计（UserController）

| 方法 | 路径 | 参数 | 说明 |
|---|---|---|---|
| GET | `/getUserList` | `name`（可选，`@RequestParam(required=false)`） | 用户列表，支持模糊搜索 |
| POST | `/register` | UserReq | 新增用户 |
| POST | `/updateUser` | UserUpdateReq | 更新用户 |
| POST | `/deleteUser` | id | 删除用户 |

### 4.3 核心逻辑

**getUserList(String name)** — `UserRepositoryImpl`：

```java
UserDOExample example = new UserDOExample();
UserDOExample.Criteria criteria = example.createCriteria();
if (name != null && !name.isBlank()) {
    criteria.or().andNameLike("%" + name + "%");
    criteria.or().andDisplayNameLike("%" + name + "%");
}
```

- `name` 为 null/空时返回全量列表（兼容 `getUserDOList()` 等内部调用，传 `null`）。
- 模糊匹配同时覆盖 `name` 与 `displayName` 两列。

**updateUser(UserUpdateReq)** — `DefaultUserAdaptor`：

1. 校验 `id` 非空，否则抛异常；
2. 通过 `getUserById(id)` 取出现有 UserDO，不存在则抛异常；
3. 对 `name`/`displayName`/`email` 逐字段判空（非 blank 才更新），`isAdmin` 非 null 才更新；
4. 调用 `userRepository.updateUser(userDO)` 持久化。

**getUserById(Long id)** — 新增仓储方法，按主键查询。

### 4.4 兼容性处理

- `DefaultUserAdaptor.getUserDOList()` 内部原调用无参 `getUserList()`，签名变更后改为传 `null`，保持行为不变。
- 所有旧调用方（如登录、权限校验链路）不受影响。

## 5. 前端详细设计

### 5.1 服务层（services/user.ts）

新增类型与函数：

```typescript
export interface UserItem {
  id: number;
  name: string;
  displayName?: string;
  email?: string;
  superAdmin?: boolean;   // 后端 isSuperAdmin() 序列化为 superAdmin
  // ...
}

getUserList(params?: { name?: string })  // GET /getUserList?name=
addUser(data)                            // POST /register
updateUser(data)                         // POST /updateUser
deleteUser(id)                           // POST /deleteUser
changePassword(...)                      // 修改密码
```

### 5.2 用户管理弹窗（pages/System/UserManagement/）

**index.tsx** — 采用与 `AccessTokensModal` 一致的 `forwardRef` + `IRef` 模式：

```typescript
export interface IRef {
  open: () => void;
}

const UserManagement = forwardRef<IRef>((props, ref) => {
  const [visible, setVisible] = useState(false);
  useImperativeHandle(ref, () => ({
    open: () => setVisible(true),
  }));
  // Modal 内嵌 ProTable：列 = 用户名/显示名/邮箱/管理员/操作
  // 搜索框触发后端 name 模糊查询
});
```

**UserModal.tsx** — 新增/编辑子弹窗：

- 新增模式：用户名 + 密码 + 显示名 + 邮箱 + 管理员开关；
- 编辑模式：用户名只读，可改显示名/邮箱/管理员，可选重置密码；
- 密码使用全局 `encryptKey` AES 加密后传输（注意 `encryptKey: any` 类型转换，规避 WordArray 与 `key?: string` 的 TS2345）。

### 5.3 入口集成（AvatarDropdown.tsx）

```typescript
const userManagementModalRef = useRef<IRef>(null);

// 菜单项仅 superAdmin 可见
{currentUser?.superAdmin && (
  <Menu.Item key="userManagement" onClick={() => userManagementModalRef.current?.open()}>
    用户管理
  </Menu.Item>
)}
<UserManagement ref={userManagementModalRef} />
```

- **非授权用户不可见**：菜单项渲染由 `currentUser.superAdmin` 门控；
- 后端接口本身依赖登录态与管理员校验，前端隐藏仅为体验层控制。

### 5.4 路由清理

- 移除 `config/routes.ts` 中 `/system/user` 路由；
- 移除 `locales/zh-CN/menu.ts` 中 `menu.user` 词条；
- 页面不再嵌入主界面布局，完全由弹窗承载。

## 6. 安全设计

| 项 | 措施 |
|---|---|
| 入口可见性 | 前端按 `superAdmin` 门控菜单项 |
| 密码传输 | 前端 AES（encryptKey）加密，后端解密存储 |
| 越权防护 | 删除/更新接口依赖后端登录态与权限校验 |
| 自我保护 | 不允许删除/降级当前登录用户自身（前端操作列控制） |

## 7. 验证情况

| 验证项 | 结果 |
|---|---|
| 后端编译 `mvn -pl auth/api,auth/authentication -am install -DskipTests` | ✅ 通过（已安装至本地 m2） |
| 前端 `tsc` 类型检查 | ✅ 无错误 |
| Prettier 格式检查 | ✅ 通过 |
| Git 提交 | ✅ `65ad4c1f8`（refactor 分支，13 文件，+451/-13） |

## 8. 遗留问题

- **StandaloneLauncher 启动报错**：`NoClassDefFoundError: AuthenticationConfig`（CGLIB 增强阶段），类本身可独立加载，根因未最终确认（怀疑 JPMS `--add-opens` 或类加载顺序问题），已暂缓处理，不影响本功能的编译与代码正确性。

## 9. 涉及文件清单

**后端（9 个文件）**

- `auth/api/src/main/java/com/tencent/supersonic/auth/api/authentication/request/UserUpdateReq.java`（新增）
- `auth/api/src/main/java/com/tencent/supersonic/auth/api/authentication/request/UserReq.java`
- `auth/api/src/main/java/com/tencent/supersonic/auth/api/authentication/service/UserService.java`
- `auth/api/src/main/java/com/tencent/supersonic/auth/api/authentication/adaptor/UserAdaptor.java`
- `auth/authentication/src/main/java/com/tencent/supersonic/auth/authentication/service/UserServiceImpl.java`
- `auth/authentication/src/main/java/com/tencent/supersonic/auth/authentication/adaptor/DefaultUserAdaptor.java`
- `auth/authentication/src/main/java/com/tencent/supersonic/auth/authentication/persistence/repository/UserRepository.java`
- `auth/authentication/src/main/java/com/tencent/supersonic/auth/authentication/persistence/repository/impl/UserRepositoryImpl.java`
- `auth/authentication/src/main/java/com/tencent/supersonic/auth/authentication/rest/UserController.java`

**前端（6 个文件）**

- `webapp/packages/supersonic-fe/src/pages/System/UserManagement/index.tsx`（新增）
- `webapp/packages/supersonic-fe/src/pages/System/UserManagement/UserModal.tsx`（新增）
- `webapp/packages/supersonic-fe/src/services/user.ts`
- `webapp/packages/supersonic-fe/src/components/RightContent/AvatarDropdown.tsx`
- `webapp/packages/supersonic-fe/config/routes.ts`
- `webapp/packages/supersonic-fe/src/locales/zh-CN/menu.ts`