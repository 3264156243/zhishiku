export const securityLevels = { INTERNAL: "内部", SENSITIVE: "敏感", CONFIDENTIAL: "机密" } as const;
export type SecurityLevel = keyof typeof securityLevels;
