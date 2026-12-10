"""Starts uno-q-live-agent's simulator exactly as `virtual_mcu.py --stage-only` does, plus a loopback
admin port the eval harness alone uses to lay out a scenario (pose, barrels) and to push MOZI over.
Nothing of the simulator itself is changed: the phone-facing surface (/stage, /api/robot/*) is the
stage-only one. Run with the uno-q-live-agent venv: python sim_launcher.py --repo <uno-q> --web-port N ...
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
import threading


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo", required=True)
    ap.add_argument("--web-port", type=int, required=True)
    ap.add_argument("--router-port", type=int, required=True)
    ap.add_argument("--admin-port", type=int, required=True)
    ap.add_argument("--robot-token", required=True)
    ap.add_argument("--seed", type=int, default=42)
    args = ap.parse_args()
    sys.path.insert(0, args.repo)
    import sim_mcu.virtual_mcu as vm
    from aiohttp import web

    holder: dict = {}
    orig_init = vm.VirtualRobotMCU.__init__

    def init(self, *a, **k):  # capture the one MCU instance run_simulator creates
        orig_init(self, *a, **k)
        holder["mcu"] = self

    vm.VirtualRobotMCU.__init__ = init
    from sim_mcu import robot_gateway as rg
    orig_gw = rg.RobotGateway.__init__

    def gw_init(self, *a, **k):  # the gateway too: a scenario can make it forget its tasks (an unknown result)
        orig_gw(self, *a, **k)
        holder["gateway"] = self

    rg.RobotGateway.__init__ = gw_init

    def truth() -> dict:
        mcu = holder["mcu"]
        with mcu._lock:
            st = mcu.mozi.telemetry()
            return {
                "x": round(mcu.x, 1), "y": round(mcu.y, 1), "hdg": round(mcu.heading_deg, 1),
                "mozi_mode": mcu.mozi.mode, "is_moving": bool(mcu.is_moving), "nav_status": mcu.nav_status,
                "control_mode": mcu.control_mode, "stop_epoch": mcu.stop_epoch,
                "gesture": st.get("gesture"), "motion": st.get("motion") or st.get("active_motion"),
                "obstacles": mcu._obstacles_payload_locked(), "sim_t": round(mcu.mozi.sim_time_s, 2),
                "tilt": round(mcu.mozi.tilt_deg, 1),
            }

    async def setup(request: web.Request) -> web.Response:
        body = await request.json()
        mcu = holder["mcu"]
        mcu.reset()
        with mcu._lock:
            pose = body.get("pose")
            if pose:
                mcu.mozi.reset_pose(x_cm=float(pose["x"]), y_cm=float(pose["y"]), heading_deg=float(pose["hdg"]))
                mcu.x, mcu.y = mcu.mozi.ground_truth_xy_cm()
                mcu.heading_deg = mcu.mozi.ground_truth_heading_deg()
                mcu.trail.clear()
        for ob in body.get("obstacles", []):
            if ob.get("delete"):
                mcu.delete_obstacle(int(ob["id"]))
            else:
                mcu.move_obstacle(int(ob["id"]), float(ob["x"]), float(ob["y"]))
        return web.json_response(truth())

    async def push(request: web.Request) -> web.Response:
        body = await request.json()
        mcu = holder["mcu"]
        res = json.loads(mcu.rpc_apply_push(float(body.get("dvx", 0.9)), float(body.get("dvy", 0.0))))
        return web.json_response(res)

    async def forget_tasks(_request: web.Request) -> web.Response:
        """The gateway loses its task records (as after a restart); the motion itself runs on."""
        gw = holder.get("gateway")
        n = len(gw._tasks) if gw else 0
        if gw:
            gw._tasks.clear()
        return web.json_response({"forgotten": n})

    async def get_truth(_request: web.Request) -> web.Response:
        return web.json_response(truth())

    async def admin() -> None:
        while "mcu" not in holder:
            await asyncio.sleep(0.05)
        app = web.Application()
        app.router.add_post("/setup", setup)
        app.router.add_post("/push", push)
        app.router.add_get("/truth", get_truth)
        app.router.add_post("/forget_tasks", forget_tasks)
        runner = web.AppRunner(app)
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", args.admin_port).start()
        print(json.dumps({"admin_ready": args.admin_port}), flush=True)

    async def both() -> None:
        sim = asyncio.create_task(vm.run_simulator(
            with_router=True, unix_path=None, tcp_host="127.0.0.1", tcp_port=args.router_port,
            web_host="127.0.0.1", web_port=args.web_port, realistic_mode=True, seed=args.seed,
            robot_token=args.robot_token, robot_planner_llm=False, stage_only=True))
        await admin()
        await sim

    import logging
    logging.basicConfig(level=logging.WARNING)
    asyncio.run(both())


if __name__ == "__main__":
    main()
