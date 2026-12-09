package com.tencent.supersonic.auth.authentication.adaptor;

import com.tencent.supersonic.auth.api.authentication.request.UserReq;
import com.tencent.supersonic.auth.authentication.persistence.dataobject.UserDO;
import com.tencent.supersonic.auth.authentication.persistence.repository.UserRepository;
import com.tencent.supersonic.common.util.ContextUtils;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultUserAdaptorTest {

    private final DefaultUserAdaptor userAdaptor = new DefaultUserAdaptor();

    @Test
    void registerStripsIsAdminWhenRequestCarriesAdminFlag() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.getUserList(null)).thenReturn(Collections.emptyList());
        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            contextUtils.when(() -> ContextUtils.getBean(UserRepository.class))
                    .thenReturn(userRepository);

            UserReq userReq = new UserReq();
            userReq.setName("alice");
            userReq.setPassword("123456");
            userReq.setIsAdmin(1);

            userAdaptor.register(userReq);

            assertEquals(0, userReq.getIsAdmin());
            ArgumentCaptor<UserDO> captor = ArgumentCaptor.forClass(UserDO.class);
            verify(userRepository).addUser(captor.capture());
            assertEquals(Integer.valueOf(0), captor.getValue().getIsAdmin());
        }
    }

    @Test
    void registerStoresIsAdminZeroWhenRequestOmitsIt() throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.getUserList(null)).thenReturn(Collections.emptyList());
        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class)) {
            contextUtils.when(() -> ContextUtils.getBean(UserRepository.class))
                    .thenReturn(userRepository);

            UserReq userReq = new UserReq();
            userReq.setName("bob");
            userReq.setPassword("123456");

            userAdaptor.register(userReq);

            ArgumentCaptor<UserDO> captor = ArgumentCaptor.forClass(UserDO.class);
            verify(userRepository).addUser(captor.capture());
            assertEquals(Integer.valueOf(0), captor.getValue().getIsAdmin());
        }
    }
}
