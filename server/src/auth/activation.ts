import { devices, sql } from '../data/db';

// Evaluate inside the activation UPDATE, in the same D1 batch as enrollment completion.
// Include revoked devices so setting up another device never reuses an earlier order.
export function nextActivationOrder(ownerId: string) {
    return sql<number>`(SELECT COALESCE(MAX(activation_order), 0) + 1 FROM ${devices} WHERE owner_id = ${ownerId})`;
}
