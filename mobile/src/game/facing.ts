import type { Facing } from '../types/protocol';

const CARDINAL_ANGLES: Record<Facing, number> = { E: 0, S: 90, W: 180, N: 270 };

export function facingRadians(facing: Facing, degrees?: number): number {
  return (degrees ?? CARDINAL_ANGLES[facing]) * Math.PI / 180;
}

export function getFacingTile(x: number, y: number, facing: Facing): { tx: number; ty: number } {
  const reach = 0.85;
  let targetX = x;
  let targetY = y;
  if (facing === 'N') targetY -= reach;
  else if (facing === 'S') targetY += reach;
  else if (facing === 'E') targetX += reach;
  else if (facing === 'W') targetX -= reach;
  return { tx: Math.floor(targetX), ty: Math.floor(targetY) };
}
