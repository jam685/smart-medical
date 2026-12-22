@echo off
rem ===== MySQL 启动脚本（需要管理员权限）=====
rem 右键此文件 → 以管理员身份运行

echo 正在启动 MySQL 9.6.0 ...
D:
cd D:\Mysql\mysql-9.6.0-winx64\bin
mysqld.exe --console

rem （窗口不要关，关掉 MySQL 就停了）
pause
