"""执行器与接口适配共用取消信号，命令行入口也能正确识别。"""


class Cancelled(Exception):
    pass
