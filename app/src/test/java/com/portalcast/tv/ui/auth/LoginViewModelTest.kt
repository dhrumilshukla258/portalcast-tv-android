package com.portalcast.tv.ui.auth

import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.ui.Copy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `only a wrong sign-in points to the code and the phone`() = runTest(dispatcher) {
        val repo = FakeAuthRepository()
        val vm = LoginViewModel(repo)
        vm.onEmailChange("tv@example.com")
        vm.onPasswordChange("x")

        repo.loginResult = Result.failure(ApiError.Unauthorized(""))
        vm.submit(); runCurrent()
        assertEquals(Copy.SignIn.WRONG_LOGIN, vm.state.value.error)
        assertEquals(Copy.SignIn.NO_PASSWORD, vm.state.value.hint)

        vm.onPasswordChange("y")
        assertNull(vm.state.value.hint)
        repo.loginResult = Result.failure(ApiError.Http(500, "down"))
        vm.submit(); runCurrent()
        assertNull(vm.state.value.hint)
    }
}
