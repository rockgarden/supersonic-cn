package com.tencent.supersonic.auth.authentication.rest;

import com.tencent.supersonic.auth.api.authentication.request.UserReq;
import com.tencent.supersonic.auth.api.authentication.request.UserUpdateReq;
import com.tencent.supersonic.auth.api.authentication.service.UserService;
import com.tencent.supersonic.common.pojo.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserControllerTest {

    private UserService userService;
    private UserController userController;
    private HttpServletRequest request;
    private HttpServletResponse response;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        userController = new UserController(userService);
        request = mock(HttpServletRequest.class);
        response = mock(HttpServletResponse.class);
    }

    private User admin(Long id, String name) {
        return new User(id, name, name, name + "@test.com", 1, null);
    }

    private User normalUser(Long id, String name) {
        return new User(id, name, name, name + "@test.com", 0, null);
    }

    @Test
    void adminCanDeleteOtherUser() throws IllegalAccessException {
        User currentUser = admin(1L, "admin");
        User targetUser = normalUser(2L, "alice");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);
        when(userService.getUserList(null)).thenReturn(List.of(currentUser, targetUser));

        userController.delete(2L, request, response);

        verify(userService).deleteUser(2L);
    }

    @Test
    void adminCannotDeleteHimselfById() {
        User currentUser = admin(1L, "admin");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);
        when(userService.getUserList(null)).thenReturn(List.of(currentUser));

        IllegalAccessException ex = assertThrows(IllegalAccessException.class,
                () -> userController.delete(1L, request, response));

        assertTrue(ex.getMessage().contains("不能删除当前登录用户"));
        verify(userService, never()).deleteUser(1L);
    }

    @Test
    void adminCannotDeleteHimselfByNameWhenIdDiffers() {
        // 当前用户 id 未落库时（如默认用户），仅靠用户名匹配也需拦截
        User currentUser = admin(null, "admin");
        User targetUser = admin(1L, "admin");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);
        when(userService.getUserList(null)).thenReturn(List.of(currentUser, targetUser));

        IllegalAccessException ex = assertThrows(IllegalAccessException.class,
                () -> userController.delete(1L, request, response));

        assertTrue(ex.getMessage().contains("不能删除当前登录用户"));
        verify(userService, never()).deleteUser(1L);
    }

    @Test
    void nonAdminCannotDeleteAnyUser() {
        User currentUser = normalUser(1L, "alice");
        User targetUser = normalUser(2L, "bob");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);
        when(userService.getUserList(null)).thenReturn(List.of(currentUser, targetUser));

        IllegalAccessException ex = assertThrows(IllegalAccessException.class,
                () -> userController.delete(2L, request, response));

        assertTrue(ex.getMessage().contains("only admin can delete user"));
        verify(userService, never()).deleteUser(2L);
    }

    @Test
    void deleteNonExistentUserThrows() {
        User currentUser = admin(1L, "admin");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);
        when(userService.getUserList(null)).thenReturn(List.of(currentUser));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> userController.delete(99L, request, response));

        assertTrue(ex.getMessage().contains("user not exist"));
        verify(userService, never()).deleteUser(99L);
    }

    @Test
    void adminCanUpdateUser() throws IllegalAccessException {
        User currentUser = admin(1L, "admin");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);

        UserUpdateReq userUpdateReq = new UserUpdateReq();
        userUpdateReq.setId(2L);
        userUpdateReq.setIsAdmin(1);

        userController.updateUser(userUpdateReq, request, response);

        verify(userService).updateUser(userUpdateReq);
    }

    @Test
    void nonAdminCannotUpdateUser() {
        User currentUser = normalUser(1L, "alice");
        when(userService.getCurrentUser(request, response)).thenReturn(currentUser);

        UserUpdateReq userUpdateReq = new UserUpdateReq();
        userUpdateReq.setId(2L);
        userUpdateReq.setIsAdmin(1);

        IllegalAccessException ex = assertThrows(IllegalAccessException.class,
                () -> userController.updateUser(userUpdateReq, request, response));

        assertTrue(ex.getMessage().contains("only admin can update user"));
        verify(userService, never()).updateUser(userUpdateReq);
    }

    @Test
    void registerForcesIsAdminToZero() {
        UserReq userReq = new UserReq();
        userReq.setName("attacker");
        userReq.setPassword("123456");
        userReq.setIsAdmin(1);

        userController.register(userReq);

        assertEquals(0, userReq.getIsAdmin());
        verify(userService).register(userReq);
    }
}
