@echo off
chcp 65001 >nul
rem ===== Smart Medical 一键启动 =====
rem 使用方法：双击运行，或放到 Windows 启动文件夹实现开机自启
rem 启动文件夹路径：shell:startup

echo ============================================
echo   Smart Medical 智慧医疗系统 - 一键启动
echo ============================================
echo.

rem --- 1. 检查 MySQL 服务 ---
echo [1/4] 检查 MySQL 服务...
sc query MySQL | findstr "RUNNING" >nul 2>&1
if %errorlevel%==0 (
    echo   ✅ MySQL 已在运行 (port 3306^)
) else (
    echo   ⏳ 正在启动 MySQL 服务...
    net start MySQL >nul 2>&1
    if %errorlevel%==0 (
        echo   ✅ MySQL 启动成功
    ) else (
        echo   ❌ MySQL 启动失败！请以管理员身份运行此脚本
        echo      右键此文件 → 以管理员身份运行
        pause
        exit /b 1
    )
)
timeout /t 3 /nobreak >nul

rem --- 2. 检查 Docker 容器 (Redis + Milvus) ---
echo [2/4] 检查 Docker 容器 (Redis + Milvus^)...
docker info >nul 2>&1
if %errorlevel%==0 (
    docker start redis milvus-standalone milvus-etcd milvus-minio >nul 2>&1
    echo   ✅ Docker 容器已启动
    echo   ⏳ 等待 Milvus 就绪...
    timeout /t 10 /nobreak >nul
) else (
    echo   ⚠️  Docker 未运行，请先启动 Docker Desktop
    echo      Redis 和 Milvus 将不可用（后端会降级运行）
)

rem --- 3. 启动后端 ---
echo [3/4] 启动后端 (Spring Boot^)...
cd /d D:\smart-medical\smart-medical-backend
start "SmartMedical-Backend" /min cmd /c "mvn spring-boot:run"
echo   ✅ 后端启动中... (http://localhost:8080/api/smart-medical/v1^)
echo   ⏳ 等待后端就绪...
timeout /t 15 /nobreak >nul

rem --- 4. 启动前端 ---
echo [4/4] 启动前端 (Vue + Vite^)...
cd /d D:\smart-medical\smart-medical-frontend
start "SmartMedical-Frontend" /min cmd /c "npm run dev"
echo   ✅ 前端启动中... (http://localhost:5173/^)

echo.
echo ============================================
echo   🎉 所有服务已启动！
echo   前端地址: http://localhost:5173/
echo   后端地址: http://localhost:8080/api/smart-medical/v1
echo ============================================
echo.
echo 提示：首次启动后端约需 15 秒，请耐心等待
echo 按任意键关闭此窗口（服务会继续运行）
pause >nul
