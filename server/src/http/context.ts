import type { Enrollment } from '../auth/device';
import type { AuthContext, Env } from '../platform/types';

export type HttpEnv = { Bindings: Env };
export type TokenEnv = HttpEnv & { Variables: { accessToken: string } };
export type DeviceEnv = TokenEnv & { Variables: { auth: AuthContext } };
export type EnrollmentEnv = TokenEnv & { Variables: { enrollment: Enrollment } };
