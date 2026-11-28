# Python 3.12 运行时与边车的无状态 FastAPI 实现相匹配。
FROM python:3.12-slim
# 禁止生成字节码文件，并让日志立即输出到容器运行时。
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
# 先安装依赖，使仅修改源码时仍能复用依赖构建层。
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
# 提供服务前放弃 root 权限。
RUN useradd --create-home --uid 10001 appuser
USER appuser
EXPOSE 8000
HEALTHCHECK --interval=30s --timeout=3s CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health')"
# 两个无状态工作进程提供基线并发能力，不共享会话状态。
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "2"]
