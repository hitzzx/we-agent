package com.android.switchaccess

import org.myemo.weagent.WeAgentService

/**
 * 系统注册入口：类名对齐系统「开关访问」，用于命中微信按服务类名匹配的无障碍白名单
 * （个微版 WorkTool 4.3.9.8 用的就是这一条）。
 *
 * 实际逻辑全部继承 [WeAgentService]。工程里只注册这一个 AccessibilityService，
 * 实例由 WeAgentService.instance 自己持有，不经过第三方库的单例缓存。
 */
class SwitchAccessService : WeAgentService()
